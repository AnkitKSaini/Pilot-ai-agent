const MAX_ROWS = 20;
const MAX_COLS = 20;
const MAX_WORDS = 80;
const DIRECTIONS = [
  [-1, -1], [-1, 0], [-1, 1],
  [0, -1],           [0, 1],
  [1, -1],  [1, 0],  [1, 1]
];

function assert(condition, message) {
  if (!condition) throw new Error(message);
}

function validPoint(point) {
  return point && Number.isFinite(point.x) && Number.isFinite(point.y) &&
    point.x >= 0 && point.x <= 1 && point.y >= 0 && point.y <= 1;
}

export function validateWordSearchState(input) {
  assert(input && typeof input === "object", "Word-search board is missing.");
  assert(input.mechanic === "word-search-grid", "This is not a verified word-search grid.");
  assert(Array.isArray(input.grid) && input.grid.length >= 3 && input.grid.length <= MAX_ROWS, "Grid row count is invalid.");
  const grid = input.grid.map((row) => {
    const letters = Array.isArray(row) ? row.map((cell) => String(cell || "").toUpperCase()) : String(row || "").toUpperCase().replace(/\s+/g, "").split("");
    assert(letters.length >= 3 && letters.length <= MAX_COLS, "Grid column count is invalid.");
    assert(letters.every((letter) => /^[A-Z]$/.test(letter)), "Every grid cell must contain exactly one A-Z letter.");
    return letters;
  });
  const width = grid[0].length;
  assert(grid.every((row) => row.length === width), "Grid rows have inconsistent lengths.");

  // When the vision model supplies per-cell confidence, validate the complete
  // matrix and reject any uncertain letter before a physical swipe is planned.
  let gridConfidence = null;
  if (input.gridConfidence != null) {
    assert(Array.isArray(input.gridConfidence) && input.gridConfidence.length === grid.length,
      "Per-cell grid confidence row count is invalid.");
    gridConfidence = input.gridConfidence.map((row) => {
      assert(Array.isArray(row) && row.length === width,
        "Per-cell grid confidence column count is invalid.");
      return row.map((value) => {
        assert(typeof value === "number" && Number.isFinite(value) && value >= 0 && value <= 1,
          "Every grid-cell confidence must be a number from 0 to 1.");
        assert(value >= 0.82, "A grid letter is below the 0.82 confidence threshold.");
        return value;
      });
    });
  }
  assert(Array.isArray(input.words) && input.words.length <= MAX_WORDS, "Target word list is invalid.");
  const words = [...new Set(input.words.map((word) => String(word || "").toUpperCase().replace(/[^A-Z]/g, "")).filter(Boolean))];
  const foundWords = Array.isArray(input.foundWords) ? [...new Set(input.foundWords.map((word) => String(word || "").toUpperCase().replace(/[^A-Z]/g, "")).filter(Boolean))] : [];
  assert(words.length + foundWords.length > 0 &&
    words.length + foundWords.length <= MAX_WORDS,
    "No valid target or completed words were detected.");
  // Prefer a complete, valid set of explicitly observed corners. Some vision
  // responses use boardCorners instead of gridCorners; accept either shape.
  const isValidCorners = (value) =>
    value && ["topLeft", "topRight", "bottomRight", "bottomLeft"].every((key) => validPoint(value[key]));
  let corners = [input.gridCorners, input.boardCorners].find(isValidCorners);

  // A model may return an explicitly observed axis-aligned rectangle instead
  // of vertices. Convert only complete normalized bounds; never infer or guess.
  if (!corners && input.gridBounds && typeof input.gridBounds === "object") {
    const { left, top, right, bottom } = input.gridBounds;
    const validBounds = [left, top, right, bottom].every((value) =>
      typeof value === "number" && Number.isFinite(value) && value >= 0 && value <= 1
    ) && right > left && bottom > top;
    if (validBounds) {
      corners = {
        topLeft: { x: left, y: top },
        topRight: { x: right, y: top },
        bottomRight: { x: right, y: bottom },
        bottomLeft: { x: left, y: bottom }
      };
    }
  }
  assert(isValidCorners(corners), "Grid corners are missing or invalid.");
  return {
    mechanic: "word-search-grid",
    grid,
    words,
    foundWords,
    gridConfidence,
    gridCorners: {
      topLeft: { x: corners.topLeft.x, y: corners.topLeft.y },
      topRight: { x: corners.topRight.x, y: corners.topRight.y },
      bottomRight: { x: corners.bottomRight.x, y: corners.bottomRight.y },
      bottomLeft: { x: corners.bottomLeft.x, y: corners.bottomLeft.y }
    }
  };
}

function wordVariants(word) {
  const variants = new Set([word]);
  // Only expand a singular target to a plural grid spelling. Never strip the
  // final S from a target that is already plural (e.g. CACTUS, HEAT, OASIS):
  // doing so creates a false shorter match on the same cells and marks a
  // perfectly valid exact word as ambiguous.
  if (word.length >= 3 && !word.endsWith("S")) {
    variants.add(word + "S");
    if (/[SXZ]$/.test(word) || /(CH|SH)$/.test(word)) variants.add(word + "ES");
    if (word.endsWith("Y") && !/[AEIOU]Y$/.test(word)) variants.add(word.slice(0, -1) + "IES");
    if (word.endsWith("F")) variants.add(word.slice(0, -1) + "VES");
    if (word.endsWith("FE")) variants.add(word.slice(0, -2) + "VES");
  }
  return [...variants];
}

function locateWord(grid, word) {
  const rows = grid.length;
  const cols = grid[0].length;
  const matches = [];
  for (let row = 0; row < rows; row += 1) {
    for (let col = 0; col < cols; col += 1) {
      if (grid[row][col] !== word[0]) continue;
      for (const [dr, dc] of DIRECTIONS) {
        const endRow = row + dr * (word.length - 1);
        const endCol = col + dc * (word.length - 1);
        if (endRow < 0 || endRow >= rows || endCol < 0 || endCol >= cols) continue;
        let matchesWord = true;
        for (let index = 1; index < word.length; index += 1) {
          if (grid[row + dr * index][col + dc * index] !== word[index]) {
            matchesWord = false;
            break;
          }
        }
        if (matchesWord) matches.push({ startRow: row, startCol: col, endRow, endCol });
      }
    }
  }
  return matches;
}

function cellCenter(row, col, rows, cols, corners) {
  const u = (col + 0.5) / cols;
  const v = (row + 0.5) / rows;
  const { topLeft: tl, topRight: tr, bottomRight: br, bottomLeft: bl } = corners;
  return {
    x: (1-u)*(1-v)*tl.x + u*(1-v)*tr.x + u*v*br.x + (1-u)*v*bl.x,
    y: (1-u)*(1-v)*tl.y + u*(1-v)*tr.y + u*v*br.y + (1-u)*v*bl.y
  };
}

/**
 * Deterministic word-search planner. It never guesses letters or cell geometry.
 * A word must have exactly one location in the supplied grid.
 */
export function planWordSearch(input) {
  const state = validateWordSearchState(input);
  const rows = state.grid.length;
  const cols = state.grid[0].length;
  const allWords = [...new Set([...state.words, ...state.foundWords])];
  // The game's target list contains only words still to find. A dark word in
  // that list is pending; faded words are already completed and must not be
  // inferred from grid highlights or touch-selection colors.
  // The current screenshot is authoritative. Never let a stale locally saved
  // completion from an earlier scan hide a word that the game still shows dark.
  const completedSet = new Set(state.foundWords);
  const completedWords = allWords.filter((word) => completedSet.has(word));
  const pending = state.words.filter((word) => !completedSet.has(word));
  const queue = {
    allWords,
    completedWords,
    pendingWords: pending
  };
  if (pending.length === 0) {
    return {
      solved: true,
      complete: true,
      remainingWords: 0,
      ...queue,
      reason: "Every target word is verified complete. Waiting for the game's explicit level-complete screen."
    };
  }
  const uniqueCandidates = [];
  const unresolvedWords = [];
  const wordDiagnostics = [];
  for (const word of pending) {
    // Picture clues may be labelled in singular form while the visible grid
    // contains the plural (e.g. PARROT -> PARROTS). Search only conservative
    // English variants, and accept them only when they resolve to one path.
    // Prefer an exact target spelling whenever it exists. A longer plural
    // spelling can contain the exact target as a prefix (HEAT inside HEATS),
    // which is not a second valid location for the listed target.
    const exactMatches = locateWord(state.grid, word).map((match) => ({
      ...match,
      matchedVariant: word
    }));
    const matches = exactMatches.length > 0
      ? exactMatches
      : wordVariants(word)
          .filter((variant) => variant !== word)
          .flatMap((variant) =>
            locateWord(state.grid, variant).map((match) => ({ ...match, matchedVariant: variant }))
          );
    const uniquePaths = new Map();
    for (const match of matches) {
      const endpoints = [
        match.startRow + ":" + match.startCol,
        match.endRow + ":" + match.endCol
      ].sort();
      uniquePaths.set(endpoints.join("|"), match);
    }
    if (uniquePaths.size === 1) {
      const match = uniquePaths.values().next().value;
      uniqueCandidates.push({ word, ...match });
      wordDiagnostics.push({ word, status: "unique", matchCount: 1, matchedVariant: match.matchedVariant || word });
    } else {
      unresolvedWords.push(word);
      wordDiagnostics.push({
        word,
        status: uniquePaths.size === 0 ? "missing" : "ambiguous",
        matchCount: uniquePaths.size,
        matchedVariant: null
      });
    }
  }

  // Different target words can resolve to the exact same cells in opposite
  // directions (for example CAT and TAC). Never swipe an ambiguous path.
  const pathKey = (candidate) => {
    const cells = [];
    const dr = Math.sign(candidate.endRow - candidate.startRow);
    const dc = Math.sign(candidate.endCol - candidate.startCol);
    const length = Math.max(
      Math.abs(candidate.endRow - candidate.startRow),
      Math.abs(candidate.endCol - candidate.startCol)
    ) + 1;
    for (let index = 0; index < length; index += 1) {
      cells.push((candidate.startRow + dr * index) + ":" + (candidate.startCol + dc * index));
    }
    return cells.sort().join("|");
  };
  const candidatesByPath = new Map();
  for (const candidate of uniqueCandidates) {
    const key = pathKey(candidate);
    const group = candidatesByPath.get(key) || [];
    group.push(candidate);
    candidatesByPath.set(key, group);
  }
  const duplicatePathWords = [];
  const candidates = [];
  for (const group of candidatesByPath.values()) {
    if (group.length > 1) duplicatePathWords.push(...group.map((candidate) => candidate.word));
    else candidates.push(group[0]);
  }
  const ambiguousWords = [...new Set([...unresolvedWords, ...duplicatePathWords])];

  // Fail closed across the COMPLETE pending target list. A valid path for one
  // word is not enough: if even one other active target cannot be located
  // exactly once, the screenshot/grid/target transcription may be incomplete.
  // Never send a partial-plan swipe based on only the first resolvable target.
  if (unresolvedWords.length > 0 || duplicatePathWords.length > 0) {
    return {
      solved: false,
      complete: false,
      reason: unresolvedWords.length > 0
        ? "At least one pending target has no unique full-letter match in the verified grid. The entire target list must be resolved before any swipe."
        : "Multiple pending targets resolve to the same physical letter path, so no swipe is safe.",
      unresolvedWords: unresolvedWords.length,
      unresolvedWordList: unresolvedWords,
      ambiguousWords,
      wordDiagnostics,
      gridDimensions: { rows, cols },
      ...queue
    };
  }
  if (candidates.length !== pending.length || candidates.length === 0) {
    return {
      solved: false,
      complete: false,
      reason: "The complete pending target list was not resolved. No swipe is safe.",
      unresolvedWords: pending.length - candidates.length,
      ambiguousWords,
      wordDiagnostics,
      gridDimensions: { rows, cols },
      ...queue
    };
  }
  const first = candidates.sort((a, b) => b.word.length - a.word.length || a.word.localeCompare(b.word))[0];
  const start = cellCenter(first.startRow, first.startCol, rows, cols, state.gridCorners);
  const end = cellCenter(first.endRow, first.endCol, rows, cols, state.gridCorners);
  return {
    solved: true,
    complete: false,
    remainingWords: pending.length,
    ...queue,
    ambiguousWords,
    wordDiagnostics,
    gridDimensions: { rows, cols },
    firstWord: first.word,
    action: { type: "swipe", startX: start.x, startY: start.y, endX: end.x, endY: end.y },
    expectedMove: { type: "word-search-selection", word: first.word },
    firstMatch: {
      startRow: first.startRow, startCol: first.startCol,
      endRow: first.endRow, endCol: first.endCol
    }
  };
}

export function verifyWordSearchMove(expectedMove, observedState) {
  const expectedWord = String(expectedMove?.word || "").toUpperCase();
  if (!/^[A-Z]{2,20}$/.test(expectedWord)) {
    return { status: "rejected", reason: "Expected word verification data is invalid." };
  }
  const clean = (items) => Array.isArray(items)
    ? [...new Set(items.map((word) => String(word || "").toUpperCase().replace(/[^A-Z]/g, ""))
        .filter((word) => /^[A-Z]{2,20}$/.test(word)))]
    : [];
  const foundWords = clean(observedState?.foundWords);
  const pendingWords = clean(observedState?.words);
  const observedStateForWord = foundWords.includes(expectedWord)
    ? "completed"
    : pendingWords.includes(expectedWord)
      ? "still-active"
      : "not-listed";

  if (observedStateForWord === "completed") {
    return {
      status: "passed",
      evidence: "found-word-list",
      word: expectedWord,
      observedState: observedStateForWord,
      observedPendingWords: pendingWords,
      observedFoundWords: foundWords
    };
  }

  const reason = observedStateForWord === "still-active"
    ? expectedWord + " is still active in the target list after the swipe. The game has not marked it completed; no duplicate swipe will be sent."
    : expectedWord + " is absent from both the active and completed target lists in the latest scan. Its state is uncertain; inspect the board before continuing.";
  return {
    status: "failed",
    word: expectedWord,
    observedState: observedStateForWord,
    observedPendingWords: pendingWords,
    observedFoundWords: foundWords,
    reason
  };
}
