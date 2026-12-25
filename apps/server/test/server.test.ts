import assert from "node:assert/strict";
import type { AddressInfo } from "node:net";
import { after, test } from "node:test";
import type { Conversation, LlmProvider, ToolResult } from "../src/llm/contract.ts";
import { createAjudaServer } from "../src/server.ts";
import { MAX_ACTIONS, type Action } from "../src/task.ts";

const servers: ReturnType<typeof createAjudaServer>[] = [];
after(() =>
  servers.forEach((s) => {
    s.closeAllConnections();
    s.close();
  }),
);

async function start(script: (call: Conversation["callTool"], conversation: Conversation) => Promise<void>) {
  const llm: LlmProvider = {
    model: "script",
    async run(conversation) {
      await script(conversation.callTool, conversation);
      return { inputTokens: 0, cachedInputTokens: 0, outputTokens: 0 };
    },
  };
  const server = createAjudaServer(llm, () => {});
  servers.push(server);
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", r));
  return `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
}

const post = (url: string, body: unknown, type = "application/json") =>
  fetch(url, { method: "POST", headers: { "content-type": type }, body: JSON.stringify(body) });
const nextAction = async (url: string, body: unknown) =>
  (await (await post(url, body)).json()) as { taskId: string; action: Action };
const hello = { request: "aumenta a letra", screen: "[1] botão" };

test("passes actions to the phone and results back to the AI", async () => {
  const seen: ToolResult[] = [];
  const base = await start(async (call) => {
    seen.push(await call("tap", { id: 1 }));
    seen.push(await call("screenshot", {}));
    seen.push(await call("finish", { message: "Pronto.", success: true }));
  });
  const first = await nextAction(`${base}/tasks`, hello);
  assert.deepEqual(first.action, { tool: "tap", input: { id: 1 } });
  const result = `${base}/tasks/${first.taskId}/result`;
  const second = await nextAction(result, { text: "tela 2" });
  assert.equal(second.action.tool, "screenshot");
  const third = await nextAction(result, { text: "foto", image: "QUJD" });
  assert.deepEqual(third.action, { tool: "finish", input: { message: "Pronto.", success: true } });
  assert.deepEqual(seen, [
    { text: "tela 2", imageBase64: undefined, isOver: false },
    { text: "foto", imageBase64: "QUJD", isOver: false },
    { text: "Done.", isOver: true },
  ]);
});

test("ends politely when the AI fails", async () => {
  const base = await start(() => Promise.reject(new Error("no credit (expected in this test)")));
  const { action } = await nextAction(`${base}/tasks`, hello);
  assert.equal(action.tool, "finish");
  assert.equal(action.input.success, false);
});

test("ends politely when the AI stops without finishing", async () => {
  const base = await start(async () => {});
  const { action } = await nextAction(`${base}/tasks`, hello);
  assert.equal(action.tool, "finish");
  assert.equal(action.input.success, false);
});

test("Stop ends the task and frees both sides", async () => {
  let afterStop: ToolResult | undefined;
  const base = await start(async (call) => {
    await call("tap", { id: 1 });
    afterStop = await call("tap", { id: 2 });
  });
  const { taskId } = await nextAction(`${base}/tasks`, hello);
  assert.equal((await post(`${base}/tasks/${taskId}/cancel`, {})).status, 200);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(afterStop?.isOver, true);
});

test("Stop before the first action also ends the task", async () => {
  let signal: AbortSignal | undefined;
  const base = await start((_call, conversation) => {
    signal = conversation.signal;
    return new Promise(() => {});
  });
  const phone = new AbortController();
  const waiting = fetch(`${base}/tasks`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(hello),
    signal: phone.signal,
  });
  setTimeout(() => phone.abort(), 50);
  await assert.rejects(waiting);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(signal?.aborted, true);
});

test("stops an AI that goes in circles", async () => {
  const base = await start(async (call) => {
    for (let i = 0; i < MAX_ACTIONS + 5; i++) await call("scroll", { direction: "down" });
  });
  const { taskId, action: first } = await nextAction(`${base}/tasks`, hello);
  let action = first;
  let n = 0;
  while (action.tool !== "finish") {
    n++;
    ({ action } = await nextAction(`${base}/tasks/${taskId}/result`, { text: "tela" }));
  }
  assert.equal(n, MAX_ACTIONS);
  assert.equal(action.input.success, false);
});

test("rejects web pages, unknown tasks and empty requests", async () => {
  const base = await start(async () => {});
  assert.equal((await post(`${base}/tasks`, hello, "text/plain")).status, 415);
  assert.equal((await post(`${base}/tasks/nope/result`, { text: "" })).status, 404);
  assert.equal((await post(`${base}/tasks`, { request: " ", screen: "" })).status, 400);
});
