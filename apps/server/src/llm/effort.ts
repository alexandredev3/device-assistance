export function checkEffort<const Level extends string>(effort: string, levels: readonly Level[]): Level {
  const level = levels.find((l) => l === effort);
  if (!level) throw new Error(`AJUDA_EFFORT must be one of: ${levels.join(", ")}`);
  return level;
}
