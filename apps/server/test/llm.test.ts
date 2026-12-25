import assert from "node:assert/strict";
import { chmodSync, mkdtempSync, readFileSync, symlinkSync } from "node:fs";
import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import type { AddressInfo } from "node:net";
import { tmpdir } from "node:os";
import { delimiter, join } from "node:path";
import { json } from "node:stream/consumers";
import { after, before, describe, test } from "node:test";
import type { Conversation, LlmProvider, ToolResult } from "../src/llm/contract.ts";
import { PROVIDERS, providerFromEnv } from "../src/llm/index.ts";
import { TOOLS } from "../src/tools.ts";

type Script = [name: string, input: object][] | "hang" | "fail";

interface Seen {
  system: string;
  message: string;
  tools: { name: string }[];
  oneToolPerTurn: boolean;
  results: { text: string; image?: string }[];
}

interface ApiRequest {
  auth: string | string[] | undefined;
  model: string;
  system: { text: string }[];
  tools: { name: string }[];
  tool_choice: { disable_parallel_tool_use: boolean };
  messages: [{ content: string }, ...{ role: string; content: ApiToolResult[] }[]];
}

interface ApiToolResult {
  content: string | [{ text: string }, { source: { data: string } }];
}

interface Backend {
  provider(script: Script): LlmProvider;
  seen(): Seen;
}

const dir = mkdtempSync(join(tmpdir(), "ajuda-test-"));

const claudeCode: Backend = {
  provider(script) {
    process.env.FAKE_CALLS = typeof script === "string" ? script : JSON.stringify(script);
    process.env.FAKE_SEEN_FILE = join(dir, "seen.json");
    return providerFromEnv({ AJUDA_PROVIDER: "claude-code" });
  },
  seen: () => JSON.parse(readFileSync(join(dir, "seen.json"), "utf8")) as Seen,
};

let script: Script = [];
let requests: ApiRequest[] = [];
const api = createServer((req, res) => void answerAsApi(req, res));
async function answerAsApi(req: IncomingMessage, res: ServerResponse) {
  const body = (await json(req)) as ApiRequest;
  requests.push({ ...body, auth: req.headers.authorization ?? req.headers["x-api-key"] });
  if (script === "hang") return;
  const send = (status: number, reply: object) =>
    res.writeHead(status, { "content-type": "application/json" }).end(JSON.stringify(reply));
  if (script === "fail") {
    return send(401, { type: "error", error: { type: "authentication_error", message: "invalid key" } });
  }
  const call = script[requests.length - 1];
  send(200, {
    id: "msg",
    type: "message",
    role: "assistant",
    model: body.model,
    content: [
      { type: "thinking", thinking: "", signature: `signature ${requests.length}` },
      call
        ? { type: "tool_use", id: `call${requests.length}`, name: call[0], input: call[1] }
        : { type: "text", text: "ok" },
    ],
    stop_reason: call ? "tool_use" : "end_turn",
    usage: { input_tokens: 10, cache_creation_input_tokens: 20, cache_read_input_tokens: 70, output_tokens: 5 },
  });
}

const anthropic: Backend = {
  provider(s) {
    script = s;
    requests = [];
    return providerFromEnv({ AJUDA_PROVIDER: "anthropic", AJUDA_API_KEY: "test-key" });
  },
  seen() {
    const { system, tools, tool_choice, messages } = requests.at(-1)!;
    const [first, ...rest] = messages;
    return {
      system: system[0].text,
      message: first.content,
      tools,
      oneToolPerTurn: tool_choice.disable_parallel_tool_use,
      results: rest
        .filter((m) => m.role === "user")
        .flatMap((m) => m.content)
        .map(({ content }) =>
          typeof content === "string" ? { text: content } : { text: content[0].text, image: content[1].source.data },
        ),
    };
  },
};

before(async () => {
  const fake = join(import.meta.dirname, "fake-claude.ts");
  chmodSync(fake, 0o755);
  symlinkSync(fake, join(dir, "claude"));
  process.env.PATH = dir + delimiter + process.env.PATH;
  await new Promise<void>((r) => api.listen(0, "127.0.0.1", r));
  process.env.ANTHROPIC_BASE_URL = `http://127.0.0.1:${(api.address() as AddressInfo).port}`;
});
after(() => {
  api.closeAllConnections();
  api.close();
});

function conversation(answers: ToolResult[] = [], signal = new AbortController().signal) {
  const calls: unknown[] = [];
  const c: Conversation = {
    system: "be kind",
    message: "aumenta a letra",
    tools: TOOLS,
    signal,
    callTool(name, input) {
      calls.push([name, input]);
      return Promise.resolve(answers[calls.length - 1]);
    },
  };
  return { c, calls };
}

const backends: Record<string, Backend> = { "claude-code": claudeCode, anthropic };

test("every provider has contract tests", () => {
  assert.deepEqual(Object.keys(backends), Object.keys(PROVIDERS));
});

for (const [name, backend] of Object.entries(backends)) {
  describe(`${name} keeps the contract`, () => {
    test("shows the model everything and runs the tools it asks for", async () => {
      const llm = backend.provider([
        ["tap", { id: 1 }],
        ["screenshot", {}],
      ]);
      const { c, calls } = conversation([
        { text: "tela 2", isOver: false },
        { text: "foto", imageBase64: "QUJD", isOver: false },
      ]);
      const usage = await llm.run(c);
      assert.deepEqual(calls, [
        ["tap", { id: 1 }],
        ["screenshot", {}],
      ]);
      const seen = backend.seen();
      assert.equal(seen.system, "be kind");
      assert.equal(seen.message, "aumenta a letra");
      assert.deepEqual(
        seen.tools.map((t) => t.name),
        TOOLS.map((t) => t.name),
      );
      assert.equal(seen.oneToolPerTurn, true);
      assert.deepEqual(
        seen.results.map((r) => [r.text, r.image]),
        [
          ["tela 2", undefined],
          ["foto", "QUJD"],
        ],
      );
      assert.equal(usage.cachedInputTokens / usage.inputTokens, 0.7);
      assert.ok(usage.outputTokens > 0);
    });

    test("asks nothing more once a tool result says that it is over", async () => {
      const llm = backend.provider([
        ["finish", { message: "Pronto.", success: true }],
        ["tap", { id: 1 }],
      ]);
      const { c, calls } = conversation([
        { text: "Done.", isOver: true },
        { text: "tela 2", isOver: true },
      ]);
      const usage = await llm.run(c);
      assert.equal(calls.length, 1);
      assert.ok(usage.outputTokens > 0);
    });

    test("ends when the model stops asking for tools", async () => {
      const { c, calls } = conversation();
      await backend.provider([]).run(c);
      assert.equal(calls.length, 0);
    });

    test("stops at once when the signal aborts", async () => {
      const ai = new AbortController();
      const { c } = conversation([], ai.signal);
      const running = backend.provider("hang").run(c);
      setTimeout(() => ai.abort(), 200);
      const started = Date.now();
      await assert.rejects(running);
      assert.ok(Date.now() - started < 5_000);
    });

    test("rejects when the AI fails", async () => {
      await assert.rejects(backend.provider("fail").run(conversation().c), /not signed in|invalid key/);
    });
  });
}

test("anthropic sends the key and its own replies back unchanged, and asks nothing more after the end", async () => {
  const llm = anthropic.provider([
    ["tap", { id: 1 }],
    ["finish", { message: "Pronto.", success: true }],
  ]);
  await llm.run(
    conversation([
      { text: "tela 2", isOver: false },
      { text: "Done.", isOver: true },
    ]).c,
  );
  assert.equal(requests.length, 2);
  assert.match(String(requests[0].auth), /test-key/);
  assert.deepEqual(requests[1].messages[1], {
    role: "assistant",
    content: [
      { type: "thinking", thinking: "", signature: "signature 1" },
      { type: "tool_use", id: "call1", name: "tap", input: { id: 1 } },
    ],
  });
});

test("the server doesn't start without a provider that can work", () => {
  assert.throws(() => providerFromEnv({}), /AJUDA_PROVIDER.*claude-code, anthropic/);
  assert.throws(() => providerFromEnv({ AJUDA_PROVIDER: "constructor" }), /AJUDA_PROVIDER/);
  assert.throws(() => providerFromEnv({ AJUDA_PROVIDER: "anthropic" }), /AJUDA_API_KEY/);
  for (const name of Object.keys(PROVIDERS)) {
    const env = { AJUDA_PROVIDER: name, AJUDA_API_KEY: "test-key", AJUDA_EFFORT: "hgih" };
    assert.throws(() => providerFromEnv(env), /AJUDA_EFFORT must be one of: low, medium/);
  }
});

test("Claude Code is refused in production", () => {
  process.env.NODE_ENV = "production";
  try {
    assert.throws(() => providerFromEnv({ AJUDA_PROVIDER: "claude-code" }), /only for development/);
  } finally {
    delete process.env.NODE_ENV;
  }
});
