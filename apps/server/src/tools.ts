import type { Tool } from "./llm/contract.ts";

const narration = {
  type: "string",
  description:
    "Optional. One very short sentence in simple Brazilian Portuguese, spoken aloud while this action runs, " +
    'such as "Estou abrindo as configurações." Use it when a new stage starts, not on every action.',
};

const risky = {
  type: "boolean",
  description:
    "Set true if this could send something, delete something, cost money, share data, or be hard to undo. " +
    "The phone then asks the person before doing it.",
};

const id = { type: "integer", description: "The number in [brackets] from the MOST RECENT screen." };

function tool(name: string, description: string, properties: Record<string, unknown>, required: string[] = []): Tool {
  return { name, description, inputSchema: { type: "object", properties, required, additionalProperties: false } };
}

export const TOOLS: Tool[] = [
  tool(
    "tap",
    "Tap an element. Returns the new screen.",
    {
      id,
      long: { type: "boolean", description: "Press and hold instead of tapping." },
      risky,
      narration,
    },
    ["id"],
  ),
  tool(
    "type_text",
    "Replace the text of an editable field. Returns the new screen.",
    {
      id,
      text: { type: "string" },
      submit: { type: "boolean", description: "Press the keyboard's Enter/Search key afterwards." },
      narration,
    },
    ["id", "text"],
  ),
  tool(
    "scroll",
    "Scroll to reveal more content. Returns the new screen.",
    {
      direction: {
        type: "string",
        enum: ["down", "up", "left", "right"],
        description: "The direction of the content you want to see.",
      },
      id: { ...id, description: "The scrollable element. Omit to scroll the main one." },
      narration,
    },
    ["direction"],
  ),
  tool(
    "swipe",
    "Swipe a finger across the middle of the screen, for galleries, sliders of pages, or dismissing things.",
    {
      direction: {
        type: "string",
        enum: ["down", "up", "left", "right"],
        description: "The direction the finger moves.",
      },
      narration,
    },
    ["direction"],
  ),
  tool(
    "set_slider",
    "Set a slider (barra deslizante) to a percentage. Returns the new screen.",
    {
      id,
      percent: { type: "integer", minimum: 0, maximum: 100 },
      narration,
    },
    ["id", "percent"],
  ),
  tool(
    "press",
    "Press a system button. Returns the new screen.",
    {
      button: { type: "string", enum: ["back", "home", "recents", "notifications", "quick_settings"] },
      narration,
    },
    ["button"],
  ),
  tool(
    "open_app",
    "Open an installed app by its name. Faster than looking for its icon.",
    {
      name: { type: "string", description: "The app's name, as in the list of installed apps." },
      narration,
    },
    ["name"],
  ),
  tool(
    "screenshot",
    "Look at a picture of the screen. Slow: use it only when the element list isn't enough, such as for photos or unlabeled buttons.",
    {},
  ),
  tool(
    "tap_point",
    "Tap a position seen in a screenshot. Use only when the thing to tap is not in the element list.",
    {
      x: { type: "integer", minimum: 0, maximum: 1000, description: "0 is the left edge, 1000 the right edge." },
      y: { type: "integer", minimum: 0, maximum: 1000, description: "0 is the top edge, 1000 the bottom edge." },
      target: { type: "string", description: 'What is there, in Brazilian Portuguese, such as "botão de tirar foto".' },
      narration,
    },
    ["x", "y", "target"],
  ),
  tool(
    "wait",
    "Wait for something to load, then return the screen.",
    {
      seconds: { type: "integer", minimum: 1, maximum: 10 },
    },
    ["seconds"],
  ),
  tool(
    "ask_user",
    "Ask the person a question aloud and get their spoken answer. Use it when information is missing or there are several matches.",
    {
      question: { type: "string", description: "One short question in simple Brazilian Portuguese." },
    },
    ["question"],
  ),
  tool(
    "finish",
    "End the task. Always call this last, whether or not the task worked.",
    {
      message: {
        type: "string",
        description:
          "What to tell the person, in one or two short sentences of simple Brazilian Portuguese. If they asked a question, answer it here. Empty only when the words were not meant for you.",
      },
      success: {
        type: "boolean",
        description: "True only if the latest screen shows the task was done, or the question was answered.",
      },
    },
    ["message", "success"],
  ),
];
