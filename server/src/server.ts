import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import { pathToFileURL } from "node:url";
import { MODEL, runWithClaudeCode } from "./claudeCode.ts";
import type { TaskRequest } from "./prompt.ts";
import { Task } from "./task.ts";
import { TOOLS } from "./tools.ts";

export type RunAi = (task: Task, request: TaskRequest, mcpUrl: string) => (now: boolean) => void;

const MAX_BODY = 8 * 1024 * 1024;

export function createAjudaServer(runAi: RunAi, log: (line: string) => void = console.log) {
  const tasks = new Map<string, Task>();

  const server = createServer(async (req, res) => {
    try {
      await route(req, res);
    } catch (e) {
      const status = e instanceof HttpError ? e.status : 500;
      if (status === 500) console.error(e);
      if (!res.headersSent) json(res, status, { error: (e as Error).message });
      else res.end();
    }
  });
  server.requestTimeout = 0;
  return server;

  async function route(req: IncomingMessage, res: ServerResponse) {
    const [, root, id, verb] = (req.url ?? "").split("/");
    if (req.method === "GET" && root === "health") return json(res, 200, { ok: true, model: MODEL });
    if (req.method !== "POST") throw new HttpError(405, "Use POST");
    // A web page can't send this content type to another origin without permission, so it can't start tasks.
    if (!req.headers["content-type"]?.startsWith("application/json")) throw new HttpError(415, "Send JSON");
    const body = await readJson(req);

    if (root === "tasks" && !id) {
      if (typeof body.request !== "string" || !body.request.trim() || typeof body.screen !== "string") {
        throw new HttpError(400, "request and screen are required");
      }
      let stop = (_now: boolean) => {};
      const task = new Task((stopped) => {
        if (stopped) log(`[${task.id.slice(0, 4)}] stopped from the phone`);
        stop(stopped);
        setTimeout(() => tasks.delete(task.id), 60_000).unref();
      });
      tasks.set(task.id, task);
      const port = (server.address() as { port: number }).port;
      stop = runAi(task, { apps: [], ...body } as TaskRequest, `http://127.0.0.1:${port}/mcp/${task.id}`);
      log(`[${task.id.slice(0, 4)}] new task`);
      cancelIfPhoneLeaves(task, res);
      return json(res, 200, { taskId: task.id, action: await task.next() });
    }

    const task = tasks.get(id ?? "");
    if (!task) throw new HttpError(404, "Unknown task");
    if (root === "mcp") return mcp(task, body, res);
    if (root === "tasks" && verb === "result") {
      if (typeof body.text !== "string") throw new HttpError(400, "text is required");
      cancelIfPhoneLeaves(task, res);
      const next = task.next();
      task.report({ text: body.text, image: body.image });
      return json(res, 200, { action: await next });
    }
    if (root === "tasks" && verb === "cancel") {
      task.cancel();
      return json(res, 200, {});
    }
    throw new HttpError(404, "Not found");
  }

  /** PARAR closes the connection. Before the first action the phone has no task number to cancel with. */
  function cancelIfPhoneLeaves(task: Task, res: ServerResponse) {
    res.on("close", () => {
      if (!res.writableFinished) task.cancel();
    });
  }

  /** The small part of the Model Context Protocol needed to offer the phone tools to Claude Code. */
  async function mcp(task: Task, msg: any, res: ServerResponse) {
    if (msg.id === undefined) return void res.writeHead(202).end();
    const reply = (result: unknown) => ({ jsonrpc: "2.0", id: msg.id, result });
    switch (msg.method) {
      case "initialize":
        return json(res, 200, reply({
          protocolVersion: msg.params.protocolVersion,
          capabilities: { tools: {} },
          serverInfo: { name: "phone", version: "1" },
        }));
      case "ping":
        return json(res, 200, reply({}));
      case "tools/list":
        return json(res, 200, reply({ tools: TOOLS }));
      case "tools/call": {
        // The person may take a minute to answer, so keep the connection visibly alive.
        res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });
        const alive = setInterval(() => res.write(": waiting\n\n"), 10_000);
        const { name, arguments: input = {} } = msg.params;
        log(`[${task.id.slice(0, 4)}] ${name} ${summary(input)}`);
        try {
          const known = TOOLS.some((t) => t.name === name);
          const r = known ? await task.act({ tool: name, input }) : { text: `ERROR: unknown tool ${name}` };
          const content: unknown[] = [{ type: "text", text: r.text }];
          if ("image" in r && r.image) content.push({ type: "image", data: r.image, mimeType: "image/jpeg" });
          res.end(`event: message\ndata: ${JSON.stringify(reply({ content }))}\n\n`);
        } finally {
          clearInterval(alive);
        }
        return;
      }
      default:
        return json(res, 200, { jsonrpc: "2.0", id: msg.id, error: { code: -32601, message: "Method not found" } });
    }
  }
}

/** What the AI typed or said can be private, so the log keeps only its length. */
function summary(input: Record<string, unknown>) {
  return Object.entries(input)
    .map(([k, v]) => (typeof v === "string" && !["direction", "button", "name"].includes(k) ? `${k}=(${v.length} chars)` : `${k}=${v}`))
    .join(" ");
}

class HttpError extends Error {
  readonly status: number;
  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

function json(res: ServerResponse, status: number, body: unknown) {
  res.writeHead(status, { "content-type": "application/json; charset=utf-8" }).end(JSON.stringify(body));
}

async function readJson(req: IncomingMessage): Promise<any> {
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const c of req) {
    size += c.length;
    if (size > MAX_BODY) throw new HttpError(413, "Too large");
    chunks.push(c);
  }
  try {
    return JSON.parse(Buffer.concat(chunks).toString("utf8"));
  } catch {
    throw new HttpError(400, "Invalid JSON");
  }
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  const port = Number(process.env.AJUDA_PORT ?? 8787);
  // Only this computer can connect. The phone reaches it through the USB cable (adb reverse).
  createAjudaServer(runWithClaudeCode).listen(port, "127.0.0.1", () => {
    console.log(`Ajuda server on http://127.0.0.1:${port}, model ${MODEL}`);
  });
}
