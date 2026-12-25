import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { SYSTEM_PROMPT, firstMessage, type TaskRequest } from "./prompt.ts";
import type { Task } from "./task.ts";

/**
 * Runs a task with the Claude Code signed in on this computer. For the developer's own testing only:
 * Anthropic doesn't allow serving other people through a personal subscription. Before anyone else uses
 * the app, replace this file with one that calls the Claude API with an API key.
 *
 * Claude Code gets no built-in tools, settings, plugins or memory, only the phone tools, and it doesn't
 * save the conversation, because screens hold private messages.
 */

export const MODEL = process.env.AJUDA_MODEL ?? "claude-sonnet-5-6";
const EFFORT = process.env.AJUDA_EFFORT ?? "low";
const emptyDir = mkdtempSync(join(tmpdir(), "ajuda-"));

export function runWithClaudeCode(task: Task, request: TaskRequest, mcpUrl: string): (now: boolean) => void {
  const env: NodeJS.ProcessEnv = {
    ENABLE_TOOL_SEARCH: "false",
    // A phone call can interrupt an action for minutes. Without the second one, Claude Code gives up after 5.
    MCP_TOOL_TIMEOUT: "1200000",
    CLAUDE_CODE_MCP_TOOL_IDLE_TIMEOUT: "1200000",
  };
  for (const [k, v] of Object.entries(process.env)) {
    // Don't inherit the state of a Claude Code session this server may have been started from.
    if (k === "CLAUDECODE" || (k.startsWith("CLAUDE_CODE_") && k !== "CLAUDE_CODE_OAUTH_TOKEN")) continue;
    env[k] ??= v;
  }

  const child = spawn(
    "claude",
    [
      "--print",
      "--model", MODEL,
      "--effort", EFFORT,
      "--system-prompt", SYSTEM_PROMPT,
      "--tools", "",
      "--setting-sources", "",
      "--disable-slash-commands",
      "--no-session-persistence",
      "--strict-mcp-config",
      "--mcp-config", JSON.stringify({ mcpServers: { phone: { type: "http", url: mcpUrl } } }),
      "--allowedTools", "mcp__phone",
      "--permission-mode", "dontAsk",
      "--output-format", "json",
    ],
    { cwd: emptyDir, env, stdio: ["pipe", "pipe", "pipe"] },
  );

  let out = "";
  let err = "";
  child.stdout.on("data", (d) => (out += d));
  child.stderr.on("data", (d) => (err += d));
  child.on("error", (e) => {
    console.error("Could not start Claude Code:", e.message);
    task.aiStopped();
  });
  child.on("close", (code) => {
    try {
      const r = JSON.parse(out);
      const seconds = (r.duration_ms / 1000).toFixed(1);
      console.log(`[${task.id.slice(0, 4)}] ended: ${r.subtype}, ${r.num_turns} turns, ${seconds}s, API price $${r.total_cost_usd?.toFixed(4)}`);
      if (r.is_error) console.error(r.result);
    } catch {
      if (!task.ended) console.error(`Claude Code exited with ${code}: ${err || out}`);
    }
    task.aiStopped();
  });
  child.stdin.end(firstMessage(request));

  return (now) => {
    // After finish, let Claude Code end by itself so that it reports the cost.
    if (now) child.kill();
    else setTimeout(() => child.kill(), 15_000).unref();
  };
}
