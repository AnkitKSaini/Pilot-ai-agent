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
  assert(Array.isArray(input.words) && input.words.length <= MAX_WORDS, "Target word list is invalid.");
  const words = [...new Set(input.words.map((word) => String(word || "").toUpperCase().replace(/[^A-Z]/g, "")).filter(Boolean))];
  const foundWords = Array.isArray(input.foundWords) ? [...new Set(input.foundWords.map((word) => String(word || "").toUpperCase().replace(/[^A-Z]/g, "")).filter(Boolean))] : [];
  // Some word-search games visibly highlight a selected word but do not expose
  // it in their remaining-word/found-word text. Keep this as separate visual
  // evidence so the verifier can distinguish it from ordinary grid matches.
  const highlightedWords = Array.isArray(input.highlightedWords)
    ? [...new Set(input.highlightedWords.map((word) => String(word || "").toUpperCase().replace(/[^A-Z]/g, "")).filter(Boolean))]
    : [];
  assert(words.length + foundWords.length + highlightedWords.length > 0 &&
    words.length + foundWords.length + highlightedWords.length <= MAX_WORDS,
    "No valid target or completed words were detected.");
  // The vision contract historically used both names for the same four
  // normalized grid vertices. Accept boardCorners as a compatibility alias;
  // never synthesize coordinates when neither field contains real points.
  const corners = input.gridCorners || input.boardCorners;
  assert(corners && ["topLeft", "topRight", "bottomRight", "bottomLeft"].every((key) => validPoint(corners[key])), "Grid corners are missing or invalid.");
  return {
    mechanic: "word-search-grid",
    grid,
    words,
    foundWords,
    highlightedWords,
    gridCorners: {
      topLeft: { x: corners.topLeft.x, y: corners.topLeft.y },
      topRight: { x: corners.topRight.x, y: corners.topRight.y },
      bottomRight: { x: corners.bottomRight.x, y: corners.bottomRight.y },
      bottomLeft: { x: corners.bottomLeft.x, y: corners.bottomLeft.y }
    }
  };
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
  const clientCompleted = Array.isArray(input.completedWords)
    ? input.completedWords.map((word) => String(word || "").toUpperCase().replace(/[^A-Z]/g, "")).filter(Boolean)
    : [];
  const allWords = [...new Set([...state.words, ...state.foundWords])];
  const completedSet = new Set([...state.foundWords, ...state.highlightedWords, ...clientCompleted]);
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
  const candidates = [];
  for (const word of pending) {
    const matches = locateWord(state.grid, word);
    if (matches.length === 1) candidates.push({ word, ...matches[0] });
  }
  if (candidates.length === 0) {
    return {
      solved: false,
      complete: false,
      reason: "No remaining word has exactly one unambiguous match in the verified letter grid.",
      unresolvedWords: pending.length,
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
  const foundWords = Array.isArray(observedState?.foundWords)
    ? observedState.foundWords.map((word) => String(word || "").toUpperCase())
    : [];
  if (foundWords.includes(expectedWord)) return { status: "passed", evidence: "found-word-list" };

  const highlightedWords = Array.isArray(observedState?.highlightedWords)
    ? observedState.highlightedWords.map((word) => String(word || "").toUpperCase())
    : [];
  if (highlightedWords.includes(expectedWord)) {
    return { status: "passed", evidence: "explicit-visible-highlight" };
  }

  return {
    status: "failed",
    reason: "The latest scan did not explicitly confirm the selected word in the found list or as a clearly highlighted completed word. Autonomous execution must stop."
  };
}
