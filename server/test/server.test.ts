import assert from "node:assert/strict";
import { after, test } from "node:test";
import { createAjudaServer, type RunAi } from "../src/server.ts";
import { MAX_ACTIONS } from "../src/task.ts";

const servers: ReturnType<typeof createAjudaServer>[] = [];
after(() => servers.forEach((s) => { s.closeAllConnections(); s.close(); }));

/** Starts a server whose "AI" is the given script, calling tools over MCP as Claude Code does. */
async function start(script: (call: (name: string, args?: object) => Promise<any>) => Promise<void>) {
  const run: RunAi = (task, _request, url) => {
    let n = 0;
    const call = async (name: string, args: object = {}) => {
      const r = await post(url, { jsonrpc: "2.0", id: ++n, method: "tools/call", params: { name, arguments: args } });
      return JSON.parse((await r.text()).split("data: ")[1]).result.content;
    };
    script(call).finally(() => task.aiStopped());
    return () => {};
  };
  const server = createAjudaServer(run, () => {});
  servers.push(server);
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", r));
  return `http://127.0.0.1:${(server.address() as any).port}`;
}

const post = (url: string, body: unknown, type = "application/json") =>
  fetch(url, { method: "POST", headers: { "content-type": type }, body: JSON.stringify(body) });
const hello = { request: "aumenta a letra", screen: "[1] botão" };

test("passes actions to the phone and results back to the AI", async () => {
  const seen: any[] = [];
  const base = await start(async (call) => {
    seen.push(await call("tap", { id: 1 }));
    seen.push(await call("screenshot"));
    await call("finish", { message: "Pronto.", success: true });
  });
  const first = await (await post(`${base}/tasks`, hello)).json();
  assert.deepEqual(first.action, { tool: "tap", input: { id: 1 } });
  const result = `${base}/tasks/${first.taskId}/result`;
  const second = await (await post(result, { text: "tela 2" })).json();
  assert.equal(second.action.tool, "screenshot");
  const third = await (await post(result, { text: "foto", image: "QUJD" })).json();
  assert.deepEqual(third.action, { tool: "finish", input: { message: "Pronto.", success: true } });
  assert.deepEqual(seen[0], [{ type: "text", text: "tela 2" }]);
  assert.deepEqual(seen[1][1], { type: "image", data: "QUJD", mimeType: "image/jpeg" });
});

test("ends politely when the AI stops without finishing", async () => {
  const base = await start(async () => {});
  const { action } = await (await post(`${base}/tasks`, hello)).json();
  assert.equal(action.tool, "finish");
  assert.equal(action.input.success, false);
});

test("Stop ends the task and frees both sides", async () => {
  let afterStop: any;
  const base = await start(async (call) => {
    await call("tap", { id: 1 });
    afterStop = await call("tap", { id: 2 });
  });
  const { taskId } = await (await post(`${base}/tasks`, hello)).json();
  assert.equal((await post(`${base}/tasks/${taskId}/cancel`, {})).status, 200);
  await new Promise((r) => setTimeout(r, 50));
  assert.match(afterStop[0].text, /over/);
});

test("Stop before the first action also ends the task", async () => {
  let stoppedNow: boolean | undefined;
  const server = createAjudaServer(() => (now) => { stoppedNow = now; }, () => {});
  servers.push(server);
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", r));
  const phone = new AbortController();
  const waiting = fetch(`http://127.0.0.1:${(server.address() as any).port}/tasks`, {
    method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(hello), signal: phone.signal,
  });
  setTimeout(() => phone.abort(), 50);
  await assert.rejects(waiting);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(stoppedNow, true);
});

test("stops an AI that goes in circles", async () => {
  const base = await start(async (call) => {
    for (let i = 0; i < MAX_ACTIONS + 5; i++) await call("scroll", { direction: "down" });
  });
  let { taskId, action } = await (await post(`${base}/tasks`, hello)).json();
  let n = 0;
  while (action.tool !== "finish") {
    n++;
    ({ action } = await (await post(`${base}/tasks/${taskId}/result`, { text: "tela" })).json());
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
