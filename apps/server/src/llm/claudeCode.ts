import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import { randomUUID } from "node:crypto";
import { once } from "node:events";
import { mkdtempSync } from "node:fs";
import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import type { AddressInfo } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { text } from "node:stream/consumers";
import type { Conversation, CreateProvider, Usage } from "./contract.ts";
import { checkEffort } from "./effort.ts";

const NO_BUILT_INS = ["--tools", "", "--setting-sources", "", "--disable-slash-commands", "--strict-mcp-config"];
const SAVE_NO_SCREENS = "--no-session-persistence";
const STOP_AND_REPORT_USAGE = "SIGINT";

interface ClaudeReport {
  is_error: boolean;
  subtype: string;
  result?: string;
  usage: {
    input_tokens: number;
    cache_creation_input_tokens: number;
    cache_read_input_tokens: number;
    output_tokens: number;
  };
  total_cost_usd: number;
}

type McpMessage = { id?: number | string } & (
  | { method: "initialize"; params: { protocolVersion: string } }
  | { method: "ping" | "tools/list" }
  | { method: "tools/call"; params: { name: string; arguments?: Record<string, unknown> } }
);

/**
 * The Claude Code signed in on this computer. For the developer's own testing only: Anthropic doesn't allow
 * serving other people through a personal subscription.
 */
export const claudeCode: CreateProvider = ({ model = "claude-sonnet-5-6", effort = "low" }) => {
  if (process.env.NODE_ENV === "production") throw new Error("The claude-code provider is only for development");
  checkEffort(effort, ["low", "medium", "high", "xhigh", "max"]);
  const emptyDir = mkdtempSync(join(tmpdir(), "ajuda-"));

  return {
    model,
    async run(conversation) {
      const secretPath = `/${randomUUID()}`;
      const mcp = createServer((req, res) => {
        const onOver = () => claude.kill(STOP_AND_REPORT_USAGE);
        answerMcp(conversation, secretPath, onOver, req, res).catch((e: Error) => res.destroy(e));
      });
      mcp.listen(0, "127.0.0.1");
      await once(mcp, "listening");
      const url = `http://127.0.0.1:${(mcp.address() as AddressInfo).port}${secretPath}`;
      const claude = startClaude(conversation, url, model, effort, emptyDir);
      try {
        return await usageOf(claude);
      } finally {
        mcp.close();
        mcp.closeAllConnections();
      }
    },
  };
};

function startClaude(
  { system, message, signal }: Conversation,
  mcpUrl: string,
  model: string,
  effort: string,
  cwd: string,
) {
  const env: NodeJS.ProcessEnv = {
    ENABLE_TOOL_SEARCH: "false",
    CLAUDE_CODE_EXTRA_BODY: JSON.stringify({ tool_choice: { type: "auto", disable_parallel_tool_use: true } }),
    // A phone call can interrupt an action for minutes. Without the second one, Claude Code gives up after 5.
    MCP_TOOL_TIMEOUT: "1200000",
    CLAUDE_CODE_MCP_TOOL_IDLE_TIMEOUT: "1200000",
  };
  for (const [k, v] of Object.entries(process.env)) {
    // Don't inherit the state of a Claude Code session this server may have been started from.
    if (k === "CLAUDECODE" || (k.startsWith("CLAUDE_CODE_") && k !== "CLAUDE_CODE_OAUTH_TOKEN")) continue;
    env[k] ??= v;
  }

  const claude = spawn(
    "claude",
    [
      "--print",
      "--model",
      model,
      "--effort",
      effort,
      "--system-prompt",
      system,
      ...NO_BUILT_INS,
      SAVE_NO_SCREENS,
      "--mcp-config",
      JSON.stringify({ mcpServers: { phone: { type: "http", url: mcpUrl } } }),
      "--allowedTools",
      "mcp__phone",
      "--permission-mode",
      "dontAsk",
      "--output-format",
      "json",
    ],
    { cwd, env, signal, stdio: ["pipe", "pipe", "pipe"] },
  );
  // If Claude Code is gone already, its other events say why.
  claude.stdin.on("error", () => {});
  claude.stdin.end(message);
  return claude;
}

function usageOf(claude: ChildProcessWithoutNullStreams) {
  return new Promise<Usage>((resolve, reject) => {
    let out = "";
    let err = "";
    claude.stdout.on("data", (d) => (out += d));
    claude.stderr.on("data", (d) => (err += d));
    claude.on("error", reject);
    claude.on("close", (code) => {
      let r: ClaudeReport;
      try {
        r = JSON.parse(out) as ClaudeReport;
      } catch {
        return reject(new Error(`Claude Code exited with ${code}: ${err || out}`));
      }
      const interrupted = claude.killed;
      if (r.is_error && !interrupted) return reject(new Error(`Claude Code failed: ${r.result ?? r.subtype}`));
      const cached = r.usage.cache_read_input_tokens;
      resolve({
        inputTokens: r.usage.input_tokens + r.usage.cache_creation_input_tokens + cached,
        cachedInputTokens: cached,
        outputTokens: r.usage.output_tokens,
        costUsd: r.total_cost_usd,
      });
    });
  });
}

async function answerMcp(
  { tools, callTool }: Conversation,
  secretPath: string,
  onOver: () => void,
  req: IncomingMessage,
  res: ServerResponse,
) {
  if (req.url !== secretPath) return void res.writeHead(404).end();
  if (req.method !== "POST") return void res.writeHead(405).end();
  const msg = JSON.parse(await text(req)) as McpMessage;
  if (msg.id === undefined) return void res.writeHead(202).end();

  const reply = (body: object) => JSON.stringify({ jsonrpc: "2.0", id: msg.id, ...body });
  const json = (body: object) => void res.writeHead(200, { "content-type": "application/json" }).end(reply(body));
  switch (msg.method) {
    case "initialize":
      return json({
        result: {
          protocolVersion: msg.params.protocolVersion,
          capabilities: { tools: {} },
          serverInfo: { name: "phone", version: "1" },
        },
      });
    case "ping":
      return json({ result: {} });
    case "tools/list":
      return json({ result: { tools } });
    case "tools/call": {
      res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });
      const heartbeat = setInterval(() => res.write(": waiting\n\n"), 10_000);
      try {
        const r = await callTool(msg.params.name, msg.params.arguments ?? {});
        if (r.isOver) return onOver();
        const content: unknown[] = [{ type: "text", text: r.text }];
        if (r.imageBase64) content.push({ type: "image", data: r.imageBase64, mimeType: "image/jpeg" });
        res.end(`event: message\ndata: ${reply({ result: { content } })}\n\n`);
      } finally {
        clearInterval(heartbeat);
      }
      return;
    }
    default:
      return json({ error: { code: -32601, message: "Method not found" } });
  }
}
