const normalizeWord = (value) => String(value || "").toUpperCase().replace(/[^A-Z]/g, "");

export function reconcileWordSearchTargetFrames(expectedTargets, frameStates, minimumVotes = 2) {
  const expected = [...new Set((Array.isArray(expectedTargets) ? expectedTargets : [])
    .map(normalizeWord).filter((word) => /^[A-Z]{2,20}$/.test(word)))].sort();
  const frames = Array.isArray(frameStates) ? frameStates : [];
  const votes = new Map(expected.map((word) => [word, { active: 0, completed: 0 }]));
  const validFrames = [];

  for (let index = 0; index < frames.length; index += 1) {
    const frame = frames[index];
    const rows = Array.isArray(frame?.states) ? frame.states : [];
    const normalized = rows.map((row) => ({
      word: normalizeWord(row?.word),
      state: String(row?.state || "").toLowerCase()
    }));
    const complete = normalized.length === expected.length &&
      new Set(normalized.map((row) => row.word)).size === expected.length &&
      expected.every((word) => normalized.some((row) => row.word === word)) &&
      normalized.every((row) => ["active", "completed", "uncertain"].includes(row.state));
    if (!complete) continue;
    validFrames.push(Number.isInteger(frame?.frame) ? frame.frame : index + 1);
    for (const row of normalized) {
      if (row.state === "active" || row.state === "completed") votes.get(row.word)[row.state] += 1;
    }
  }

  const diagnostics = expected.map((word) => {
    const tally = votes.get(word);
    const winner = tally.completed >= minimumVotes && tally.completed > tally.active
      ? "completed"
      : tally.active >= minimumVotes && tally.active > tally.completed
        ? "active"
        : "uncertain";
    return { word, state: winner, activeVotes: tally.active, completedVotes: tally.completed };
  });
  const classificationCertain = expected.length > 0 && diagnostics.every((row) => row.state !== "uncertain");
  return {
    classificationCertain,
    words: diagnostics.filter((row) => row.state === "active").map((row) => row.word),
    foundWords: diagnostics.filter((row) => row.state === "completed").map((row) => row.word),
    diagnostics,
    validFrames
  };
}
