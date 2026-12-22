/**
 * GAMEPILOT AI — Universal Game Recognition Registry
 *
 * Deterministic first-pass classifier for game metadata and OCR/accessibility
 * text. It does not claim to understand pixels by itself; a vision provider
 * should supply the observations consumed here.
 *
 * Safety: recognition only. This module never executes gestures or interacts
 * with rewards, ads, payment flows, referrals, or anti-cheat mechanisms.
 */

const GAME_TYPES = Object.freeze({
  SLIDING_TRAFFIC: "sliding-traffic",
  WORD_SEARCH: "word-search",
  SLIDING_PUZZLE: "sliding-puzzle",
  PARKING_PUZZLE: "parking-puzzle",
  MATCH_THREE: "match-three",
  MAZE: "maze",
  TILE_PUZZLE: "tile-puzzle",
  PATHFINDING: "pathfinding",
  BLOCK_PUZZLE: "block-puzzle",
  ARCADE: "arcade",
  LOGIC_PUZZLE: "logic-puzzle",
  UNKNOWN: "unknown"
});

const PHASES = new Set([
  "gameplay",
  "menu",
  "loading",
  "level-complete",
  "level-failed",
  "ad",
  "overlay",
  "unknown"
]);

const ADAPTERS = Object.freeze([
  {
    id: "word-search-explorer",
    gameType: GAME_TYPES.WORD_SEARCH,
    label: "Word Search Explorer",
    aliases: ["word search explorer", "in.playsimple.wordsearch", "word search"],
    keywords: ["find the hidden words", "swipe your fingers", "hidden in the letter grid", "find words in the grid"],
    mechanics: ["word-search-grid"],
    solver: "word-search",
    supported: true
  },
  {
    id: "sliding-traffic",
    gameType: GAME_TYPES.SLIDING_TRAFFIC,
    label: "Sliding Traffic Puzzle",
    aliases: ["rush hour", "traffic jam", "unblock car", "car escape", "car park 3d", "parking jam 3d"],
    keywords: ["slide the cars", "move vehicles", "free the red car", "clear the exit"],
    mechanics: ["grid", "fixed-lane-sliding", "vehicle-orientation"],
    solver: "sliding-traffic",
    supported: true
  },
  {
    id: "parking-puzzle",
    gameType: GAME_TYPES.PARKING_PUZZLE,
    label: "Parking Puzzle",
    aliases: ["car parking puzzle", "parking jam", "car park puzzle"],
    keywords: ["move the cars", "clear the parking lot", "drive the car out"],
    mechanics: ["vehicle-routing", "grid"],
    solver: "parking-puzzle",
    supported: true
  },
  {
    id: "sliding-puzzle",
    gameType: GAME_TYPES.SLIDING_PUZZLE,
    label: "Sliding Tile Puzzle",
    aliases: ["15 puzzle", "number puzzle", "picture sliding puzzle"],
    keywords: ["move tiles", "arrange in order", "empty space", "blank tile"],
    mechanics: ["sliding-tiles", "single-empty-cell"],
    solver: null,
    supported: false
  },
  {
    id: "match-three",
    gameType: GAME_TYPES.MATCH_THREE,
    label: "Match-3 Puzzle",
    aliases: ["match 3", "match-three", "jewel match", "candy match"],
    keywords: ["match three", "match 3", "swap adjacent", "collect gems", "clear the candies"],
    mechanics: ["tile-matching", "swap-adjacent"],
    solver: null,
    supported: false
  },
  {
    id: "maze",
    gameType: GAME_TYPES.MAZE,
    label: "Maze Game",
    aliases: ["maze", "labyrinth"],
    keywords: ["find the exit", "reach the goal", "navigate the maze"],
    mechanics: ["maze-navigation", "grid-path"],
    solver: null,
    supported: false
  },
  {
    id: "pathfinding",
    gameType: GAME_TYPES.PATHFINDING,
    label: "Pathfinding Puzzle",
    aliases: ["connect the dots", "draw a path", "flow puzzle"],
    keywords: ["connect the points", "draw a path", "connect matching colors", "reach the destination"],
    mechanics: ["path-connection", "route-planning"],
    solver: null,
    supported: false
  },
  {
    id: "block-puzzle",
    gameType: GAME_TYPES.BLOCK_PUZZLE,
    label: "Block Puzzle",
    aliases: ["wood block puzzle", "block blast", "fit the blocks"],
    keywords: ["place the blocks", "fill a row", "clear a column", "fit shapes"],
    mechanics: ["shape-placement", "row-column-clear"],
    solver: null,
    supported: false
  },
  {
    id: "tile-puzzle",
    gameType: GAME_TYPES.TILE_PUZZLE,
    label: "Tile Puzzle",
    aliases: ["mahjong solitaire", "tile matching"],
    keywords: ["match identical tiles", "remove matching pairs", "clear all tiles"],
    mechanics: ["tile-selection", "pair-matching"],
    solver: null,
    supported: false
  },
  {
    id: "arcade",
    gameType: GAME_TYPES.ARCADE,
    label: "Arcade Game",
    aliases: ["runner game", "endless runner", "platform game"],
    keywords: ["avoid obstacles", "collect coins", "survive as long as possible", "jump over"],
    mechanics: ["real-time-control", "reaction"],
    solver: null,
    supported: false
  },
  {
    id: "logic-puzzle",
    gameType: GAME_TYPES.LOGIC_PUZZLE,
    label: "Logic Puzzle",
    aliases: ["brain teaser", "riddle game", "logic game"],
    keywords: ["solve the puzzle", "which one is correct", "use logic", "find the solution"],
    mechanics: ["rule-inference", "constraint-solving"],
    solver: null,
    supported: false
  }
]);

function normalizeText(value) {
  return String(value || "")
    .normalize("NFKC")
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, " ")
    .trim();
}

function includesPhrase(text, phrase) {
  const normalizedPhrase = normalizeText(phrase);
  return normalizedPhrase.length > 0 && (" " + text + " ").includes(" " + normalizedPhrase + " ");
}

function uniqueStrings(values) {
  return [...new Set((Array.isArray(values) ? values : [])
    .filter((value) => typeof value === "string")
    .map((value) => value.trim())
    .filter(Boolean))];
}

function safePhase(value) {
  return PHASES.has(value) ? value : "unknown";
}

function scoreAdapter(adapter, evidence) {
  let score = 0;
  const reasons = [];
  const title = normalizeText(evidence.gameTitle);
  const packageName = normalizeText(evidence.packageName);
  const instructionText = normalizeText(evidence.instructionText);
  const visibleText = normalizeText(evidence.visibleText);
  const combined = [title, packageName, instructionText, visibleText].filter(Boolean).join(" ");

  for (const alias of adapter.aliases) {
    if (includesPhrase(title, alias) || includesPhrase(packageName, alias)) {
      score += 0.48;
      reasons.push("title-or-package:" + alias);
    }
  }

  for (const keyword of adapter.keywords) {
    if (includesPhrase(instructionText, keyword)) {
      score += 0.22;
      reasons.push("instruction:" + keyword);
    } else if (includesPhrase(visibleText, keyword)) {
      score += 0.12;
      reasons.push("visible-text:" + keyword);
    }
  }

  // A title match is stronger than generic gameplay words. Keep the score
  // bounded so callers can use one stable confidence threshold.
  return {
    score: Math.min(1, score),
    reasons,
    hasTextEvidence: combined.length > 0
  };
}

/**
 * Classify a game from trusted metadata and OCR/accessibility observations.
 *
 * @param {object} input
 * @param {string} [input.gameTitle]
 * @param {string} [input.packageName]
 * @param {string} [input.instructionText]
 * @param {string|string[]} [input.visibleText]
 * @param {string} [input.gamePhase]
 * @param {object} [input.vision]
 * @returns {object} normalized recognition result
 */
export function recognizeGame(input = {}) {
  const visibleText = Array.isArray(input.visibleText)
    ? input.visibleText.join(" ")
    : String(input.visibleText || "");

  const evidence = {
    gameTitle: String(input.gameTitle || ""),
    packageName: String(input.packageName || ""),
    instructionText: String(input.instructionText || ""),
    visibleText
  };

  const phase = safePhase(input.gamePhase);
  if (phase !== "gameplay") {
    return {
      recognized: false,
      gameType: GAME_TYPES.UNKNOWN,
      adapterId: null,
      displayName: "Not in active gameplay",
      confidence: 0,
      gamePhase: phase,
      supportedForSolving: false,
      requiresHumanReview: phase === "unknown" || phase === "overlay",
      evidence: [],
      reason: "Game classification is paused until an active gameplay screen is confirmed."
    };
  }

  const ranked = ADAPTERS.map((adapter) => ({
    adapter,
    ...scoreAdapter(adapter, evidence)
  })).sort((a, b) => b.score - a.score);

  const best = ranked[0];
  const second = ranked[1];
  const minimumConfidence = 0.22;
  const ambiguityGap = 0.08;

  if (!best || best.score < minimumConfidence || !best.hasTextEvidence) {
    return {
      recognized: false,
      gameType: GAME_TYPES.UNKNOWN,
      adapterId: null,
      displayName: "Unknown game",
      confidence: best ? best.score : 0,
      gamePhase: phase,
      supportedForSolving: false,
      requiresHumanReview: true,
      evidence: [],
      reason: "Insufficient title or instruction evidence. Request a clearer screenshot or user guidance."
    };
  }

  if (second && best.score - second.score < ambiguityGap) {
    return {
      recognized: false,
      gameType: GAME_TYPES.UNKNOWN,
      adapterId: null,
      displayName: "Ambiguous game",
      confidence: best.score,
      gamePhase: phase,
      supportedForSolving: false,
      requiresHumanReview: true,
      candidates: ranked.slice(0, 3).map((item) => ({
        adapterId: item.adapter.id,
        gameType: item.adapter.gameType,
        displayName: item.adapter.label,
        confidence: item.score
      })),
      evidence: best.reasons,
      reason: "Multiple game types have similar evidence; do not select a solver automatically."
    };
  }

  const adapter = best.adapter;
  const visionMechanic = input.vision && typeof input.vision.mechanic === "string"
    ? input.vision.mechanic
    : null;
  const mechanicMatches = !visionMechanic || adapter.mechanics.includes(visionMechanic);

  if (!mechanicMatches) {
    return {
      recognized: false,
      gameType: GAME_TYPES.UNKNOWN,
      adapterId: null,
      displayName: "Mechanic mismatch",
      confidence: best.score,
      gamePhase: phase,
      supportedForSolving: false,
      requiresHumanReview: true,
      evidence: best.reasons,
      reason: "Text classification conflicts with the visual mechanic. Request a fresh scan."
    };
  }

  return {
    recognized: true,
    gameType: adapter.gameType,
    adapterId: adapter.id,
    displayName: adapter.label,
    confidence: best.score,
    gamePhase: phase,
    mechanics: adapter.mechanics,
    solver: adapter.solver,
    supportedForSolving: adapter.supported && Boolean(adapter.solver),
    requiresHumanReview: !adapter.supported,
    evidence: best.reasons,
    reason: adapter.supported
      ? "A known game adapter matched. Validate the visual game state before planning."
      : "Game type identified, but a solver is not implemented yet. Do not execute gameplay actions."
  };
}

export function listGameAdapters() {
  return ADAPTERS.map((adapter) => ({
    id: adapter.id,
    gameType: adapter.gameType,
    displayName: adapter.label,
    mechanics: [...adapter.mechanics],
    solver: adapter.solver,
    supportedForSolving: adapter.supported && Boolean(adapter.solver)
  }));
}

export { GAME_TYPES };
