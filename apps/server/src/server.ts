import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import { pathToFileURL } from "node:url";
import type { LlmProvider, Usage } from "./llm/contract.ts";
import { providerFromEnv } from "./llm/index.ts";
import { SYSTEM_PROMPT, firstMessage, type TaskRequest } from "./prompt.ts";
import { Task } from "./task.ts";
import { TOOLS } from "./tools.ts";

const MAX_BODY = 8 * 1024 * 1024;

export function createAjudaServer(llm: LlmProvider, log: (line: string) => void = console.log) {
  const tasks = new Map<string, Task>();

  const server = createServer((req, res) => {
    route(req, res).catch((e: unknown) => {
      const status = e instanceof HttpError ? e.status : 500;
      if (status === 500) console.error(e);
      if (!res.headersSent) json(res, status, { error: (e as Error).message });
      else res.end();
    });
  });
  server.requestTimeout = 0;
  return server;

  async function route(req: IncomingMessage, res: ServerResponse) {
    const [, root, id, verb] = (req.url ?? "").split("/");
    if (req.method === "GET" && root === "health") return json(res, 200, { ok: true });
    if (req.method !== "POST") throw new HttpError(405, "Use POST");
    // A web page can't send this content type to another origin without permission, so it can't start tasks.
    if (!req.headers["content-type"]?.startsWith("application/json")) throw new HttpError(415, "Send JSON");
    const body = await readJson(req);

    if (root === "tasks" && !id) {
      const { request, screen } = body;
      if (typeof request !== "string" || !request.trim() || typeof screen !== "string") {
        throw new HttpError(400, "request and screen are required");
      }
      const ai = new AbortController();
      const task = new Task((stopped) => {
        if (stopped) {
          log(`${tag(task)} stopped from the phone`);
          ai.abort();
        }
        setTimeout(() => tasks.delete(task.id), 60_000).unref();
      });
      tasks.set(task.id, task);
      log(`${tag(task)} new task`);
      void runAi(task, { apps: [], ...body, request, screen }, ai.signal);
      cancelIfPhoneLeaves(task, res);
      return json(res, 200, { taskId: task.id, action: await task.next() });
    }

    const task = tasks.get(id ?? "");
    if (!task) throw new HttpError(404, "Unknown task");
    if (root === "tasks" && verb === "result") {
      if (typeof body.text !== "string") throw new HttpError(400, "text is required");
      if (body.image !== undefined && typeof body.image !== "string") throw new HttpError(400, "image must be text");
      cancelIfPhoneLeaves(task, res);
      const next = task.next();
      task.report({ text: body.text, imageBase64: body.image });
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

  async function runAi(task: Task, request: TaskRequest, signal: AbortSignal) {
    const started = Date.now();
    try {
      const usage = await llm.run({
        system: SYSTEM_PROMPT,
        message: firstMessage(request),
        tools: TOOLS,
        signal,
        async callTool(name, input) {
          log(`${tag(task)} ${name} ${summary(input)}`);
          const known = TOOLS.some((t) => t.name === name);
          const result = known ? await task.act({ tool: name, input }) : { text: `ERROR: unknown tool ${name}` };
          return { ...result, isOver: task.ended };
        },
      });
      log(`${tag(task)} ended: ${((Date.now() - started) / 1000).toFixed(1)}s, ${cost(usage)}`);
    } catch (e) {
      if (!signal.aborted) console.error(`${tag(task)} the AI failed: ${(e as Error).message}`);
    } finally {
      task.aiStopped();
    }
  }
}

const tag = (task: Task) => `[${task.id.slice(0, 4)}]`;

function cost(u: Usage) {
  const tokens = `${u.inputTokens} tokens in (${u.cachedInputTokens} cached), ${u.outputTokens} out`;
  return u.costUsd === undefined ? tokens : `${tokens}, API price $${u.costUsd.toFixed(4)}`;
}

/** What the AI typed or said can be private, so the log keeps only its length. */
function summary(input: Record<string, unknown>) {
  return Object.entries(input)
    .map(([k, v]) =>
      typeof v === "string" && !["direction", "button", "name"].includes(k)
        ? `${k}=(${v.length} chars)`
        : `${k}=${String(v)}`,
    )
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

async function readJson(req: IncomingMessage): Promise<Record<string, unknown>> {
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const c of req as AsyncIterable<Buffer>) {
    size += c.length;
    if (size > MAX_BODY) throw new HttpError(413, "Too large");
    chunks.push(c);
  }
  try {
    return JSON.parse(Buffer.concat(chunks).toString("utf8")) as Record<string, unknown>;
  } catch {
    throw new HttpError(400, "Invalid JSON");
  }
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  const port = Number(process.env.AJUDA_PORT ?? 8787);
  const llm = providerFromEnv(process.env);
  // Only this computer can connect. The phone reaches it through the USB cable (adb reverse).
  createAjudaServer(llm).listen(port, "127.0.0.1", () => {
    console.log(`Ajuda server on http://127.0.0.1:${port}, model ${llm.model}`);
  });
}
