import { randomUUID } from "node:crypto";

export interface Action {
  tool: string;
  input: Record<string, unknown>;
}

export interface ActionResult {
  text: string;
  /** Base64 JPEG, only for the screenshot tool. */
  imageBase64?: string;
}

const PROBLEM = "Desculpe, tive um problema e não consegui terminar. Vamos tentar de novo?";
export const MAX_ACTIONS = 40;
/** Long enough for the person to think about a question, or for a call that interrupts the task. After that the phone is assumed to be gone. */
const PHONE_TIMEOUT_MS = 15 * 60_000;

/**
 * One request from the person. It is the meeting point between two sides that each wait for the other:
 * the AI calls a tool and waits for its result, and the phone reports a result and waits for the next action.
 */
export class Task {
  readonly id = randomUUID();
  readonly createdAt = Date.now();
  private actions = 0;
  private over = false;
  private queued?: Action;
  private phone?: (a: Action) => void;
  private ai?: (r: ActionResult) => void;
  private readonly onEnd: (stopped: boolean) => void;

  /** [onEnd] is told whether the task was stopped, instead of ending by itself. */
  constructor(onEnd: (stopped: boolean) => void) {
    this.onEnd = onEnd;
  }

  get ended() {
    return this.over;
  }

  /** AI side: run one action on the phone. */
  act(action: Action): Promise<ActionResult> {
    if (this.over) return Promise.resolve({ text: "The task is over." });
    if (this.ai) return Promise.resolve({ text: "ERROR: another action is still running. Take one action at a time." });
    if (action.tool === "finish") {
      this.end(action);
      return Promise.resolve({ text: "Done." });
    }
    if (++this.actions > MAX_ACTIONS) {
      this.end({
        tool: "finish",
        input: { message: "Isso está demorando demais, então eu parei. Vamos tentar de outro jeito?", success: false },
      });
      return Promise.resolve({ text: "The task is over: too many actions." });
    }
    const result = new Promise<ActionResult>((resolve) => (this.ai = resolve));
    const gone = setTimeout(() => this.cancel(), PHONE_TIMEOUT_MS);
    this.deliver(action);
    return result.finally(() => clearTimeout(gone));
  }

  /** Phone side: wait for the next action. */
  next(): Promise<Action> {
    if (this.queued) {
      const a = this.queued;
      this.queued = undefined;
      return Promise.resolve(a);
    }
    if (this.over) return Promise.resolve({ tool: "finish", input: { message: PROBLEM, success: false } });
    return new Promise((resolve) => (this.phone = resolve));
  }

  /** Phone side: report what the last action did. */
  report(result: ActionResult) {
    const ai = this.ai;
    this.ai = undefined;
    ai?.(result);
  }

  /** The AI stopped without calling finish. */
  aiStopped() {
    if (!this.over) this.end({ tool: "finish", input: { message: PROBLEM, success: false } });
  }

  /** The person pressed Stop, or the phone is gone. */
  cancel() {
    if (!this.over) this.end({ tool: "finish", input: { message: "", success: false } }, true);
  }

  private end(last: Action, stopped = false) {
    this.over = true;
    this.deliver(last);
    this.report({ text: "The person stopped the task." });
    this.onEnd(stopped);
  }

  private deliver(a: Action) {
    const phone = this.phone;
    this.phone = undefined;
    if (phone) phone(a);
    else this.queued = a;
  }
}
