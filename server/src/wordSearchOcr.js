const DIRECTIONS = [
  [-1, -1], [-1, 0], [-1, 1],
  [0, -1],           [0, 1],
  [1, -1],  [1, 0],  [1, 1]
];

const cleanLetters = (value) => String(value || "").toUpperCase().replace(/[^A-Z]/g, "");

function wordVariants(word) {
  const variants = new Set([word]);
  if (word.length >= 3) {
    if (word.endsWith("S")) variants.add(word.slice(0, -1));
    else {
      variants.add(word + "S");
      if (/[SXZ]$/.test(word) || /(CH|SH)$/.test(word)) variants.add(word + "ES");
      if (word.endsWith("Y") && !/[AEIOU]Y$/.test(word)) variants.add(word.slice(0, -1) + "IES");
      if (word.endsWith("F")) variants.add(word.slice(0, -1) + "VES");
      if (word.endsWith("FE")) variants.add(word.slice(0, -2) + "VES");
    }
  }
  return [...variants];
}

function locatePaths(grid, word) {
  const paths = new Map();
  for (let row = 0; row < grid.length; row += 1) {
    for (let col = 0; col < grid[0].length; col += 1) {
      for (const [dr, dc] of DIRECTIONS) {
        const endRow = row + dr * (word.length - 1);
        const endCol = col + dc * (word.length - 1);
        if (endRow < 0 || endRow >= grid.length || endCol < 0 || endCol >= grid[0].length) continue;
        let matches = true;
        for (let index = 0; index < word.length; index += 1) {
          if (grid[row + dr * index][col + dc * index] !== word[index]) {
            matches = false;
            break;
          }
        }
        if (matches) {
          const endpoints = [[row, col], [endRow, endCol]]
            .map(([r, c]) => r + ":" + c).sort().join("|");
          paths.set(endpoints, { startRow: row, startCol: col, endRow, endCol });
        }
      }
    }
  }
  return [...paths.values()];
}

function median(values) {
  const sorted = [...values].sort((a, b) => a - b);
  if (!sorted.length) return 0;
  const middle = Math.floor(sorted.length / 2);
  return sorted.length % 2 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2;
}

function makeRows(items) {
  const rows = [];
  const singleLetters = items.filter((item) => item.text.length === 1);
  const heights = singleLetters.map((item) => item.bottom - item.top).filter((value) => value > 0);
  // ML Kit boxes can have noticeably different glyph heights. A slightly wider
  // band keeps letters from the same visual row together without merging adjacent rows.
  const rowTolerance = Math.max(0.004, median(heights) * 1.25);

  for (const item of [...singleLetters].sort((a, b) => centerY(a) - centerY(b))) {
    const y = centerY(item);
    let row = rows.find((candidate) => Math.abs(candidate.centerY - y) <= rowTolerance);
    if (!row) {
      row = { cells: [], centerY: y };
      rows.push(row);
    }
    row.cells.push(item);
    row.centerY = row.cells.reduce((sum, cell) => sum + centerY(cell), 0) / row.cells.length;
  }

  const candidates = rows
    .map((row) => {
      const cells = row.cells.sort((a, b) => centerX(a) - centerX(b));
      return {
        cells,
        text: cells.map((cell) => cell.text).join(""),
        centerY: row.centerY,
        left: Math.min(...cells.map((cell) => cell.left)),
        right: Math.max(...cells.map((cell) => cell.right)),
        top: Math.min(...cells.map((cell) => cell.top)),
        bottom: Math.max(...cells.map((cell) => cell.bottom)),
        confidence: Math.min(...cells.map((cell) => cell.confidence))
      };
    })
    .filter((row) => row.cells.length >= 3 && row.cells.length <= 20);

  for (const item of items.filter((entry) => entry.text.length >= 3 && entry.text.length <= 20)) {
    const count = item.text.length;
    const cells = Array.from({ length: count }, (_, index) => {
      const x = item.left + ((index + 0.5) / count) * (item.right - item.left);
      return {
        text: item.text[index],
        left: item.left + (index / count) * (item.right - item.left),
        right: item.left + ((index + 1) / count) * (item.right - item.left),
        top: item.top,
        bottom: item.bottom,
        confidence: item.confidence,
        centerX: x
      };
    });
    candidates.push({
      cells,
      text: item.text,
      centerY: centerY(item),
      left: item.left,
      right: item.right,
      top: item.top,
      bottom: item.bottom,
      confidence: item.confidence,
      source: item
    });
  }
  return candidates;
}

function centerX(item) { return (item.left + item.right) / 2; }
function centerY(item) { return (item.top + item.bottom) / 2; }

function selectTargetRegion(candidates) {
  if (!candidates.length) return null;
  const remaining = new Set(candidates);
  const clusters = [];
  while (remaining.size) {
    const seed = remaining.values().next().value;
    remaining.delete(seed);
    const cluster = [seed];
    for (let index = 0; index < cluster.length; index += 1) {
      const current = cluster[index];
      for (const candidate of [...remaining]) {
        const dx = centerX(current) - centerX(candidate);
        const dy = centerY(current) - centerY(candidate);
        if (Math.hypot(dx, dy) <= 0.30) {
          remaining.delete(candidate);
          cluster.push(candidate);
        }
      }
    }
    clusters.push(cluster);
  }
  clusters.sort((a, b) => b.length - a.length);
  if (clusters.length > 1 && clusters[0].length === clusters[1].length) return null;
  const selected = clusters[0];
  if (selected.length < 3) return null;
  return {
    items: selected,
    bounds: {
      left: Math.min(...selected.map((item) => item.left)),
      top: Math.min(...selected.map((item) => item.top)),
      right: Math.max(...selected.map((item) => item.right)),
      bottom: Math.max(...selected.map((item) => item.bottom))
    },
    ignoredMatchingTextCount: candidates.length - selected.length
  };
}

function selectGridRows(candidates) {
  const byWidth = new Map();
  for (const row of candidates) {
    const group = byWidth.get(row.cells.length) || [];
    group.push(row);
    byWidth.set(row.cells.length, group);
  }

  const groups = [];
  for (const [columns, sourceRows] of byWidth) {
    if (sourceRows.length < 3) continue;
    const sorted = sourceRows.sort((a, b) => a.centerY - b.centerY);
    const deduped = [];
    for (const row of sorted) {
      const previous = deduped[deduped.length - 1];
      if (previous && Math.abs(previous.centerY - row.centerY) < 0.006) {
        if (row.confidence > previous.confidence) deduped[deduped.length - 1] = row;
      } else deduped.push(row);
    }
    if (deduped.length < 3) continue;
    const gaps = deduped.slice(1).map((row, index) => row.centerY - deduped[index].centerY);
    const gapMedian = median(gaps);
    if (gapMedian <= 0) continue;
    if (gaps.some((gap) => Math.abs(gap - gapMedian) > gapMedian * 0.35)) continue;

    const cellXs = Array.from({ length: columns }, (_, col) =>
      median(deduped.map((row) => centerX(row.cells[col])))
    );
    const steps = cellXs.slice(1).map((x, index) => x - cellXs[index]);
    const stepMedian = median(steps);
    if (stepMedian <= 0 || steps.some((step) => Math.abs(step - stepMedian) > stepMedian * 0.35)) continue;
    if (deduped.some((row) => row.cells.some((cell, col) =>
      Math.abs(centerX(cell) - cellXs[col]) > stepMedian * 0.32
    ))) continue;

    groups.push({ rows: deduped, columns, score: deduped.length * columns });
  }
  groups.sort((a, b) => b.score - a.score);
  return groups[0] || null;
}

/**
 * Builds a conservative local Word Search board from on-device ML Kit OCR.
 * It only accepts readable letter matrices and text target tiles with clearly
 * separable contrast. Picture clues and uncertain colors deliberately fall
 * back to cloud vision.
 */
export function parseWordSearchOcr(input) {
  if (!input || !Array.isArray(input.lines) || input.lines.length < 6) {
    return { accepted: false, reason: "Not enough on-device OCR text was detected." };
  }
  const detectedLevel = String(input.level || "").match(/\d{1,5}/)?.[0] || null;
  if (!detectedLevel) {
    return { accepted: false, reason: "A visible game level label was not recognized locally." };
  }
  // OCR often sees unrelated banners, level statistics and decorative text.
  // Filter by confidence first, then validate every token that geometrically
  // belongs to the puzzle. A low-confidence puzzle letter/target still fails closed.
  const parsedItems = input.lines.map((line) => ({
    text: cleanLetters(line?.text),
    left: Number(line?.left),
    top: Number(line?.top),
    right: Number(line?.right),
    bottom: Number(line?.bottom),
    confidence: Number(line?.confidence),
    contrast: Number(line?.contrast)
  })).filter((item) =>
    item.text.length >= 1 && item.text.length <= 20 &&
    [item.left, item.top, item.right, item.bottom, item.confidence, item.contrast].every(Number.isFinite) &&
    item.left >= 0 && item.top >= 0 && item.right <= 1 && item.bottom <= 1 &&
    item.right > item.left && item.bottom > item.top &&
    item.confidence >= 0 && item.confidence <= 1 &&
    item.contrast >= 0 && item.contrast <= 255
  );
  const MIN_PUZZLE_OCR_CONFIDENCE = 0.82;
  const items = parsedItems.filter((item) => item.confidence >= MIN_PUZZLE_OCR_CONFIDENCE);
  if (items.length < 6) {
    return { accepted: false, reason: "Too few high-confidence puzzle text tokens remain after filtering unrelated screen text." };
  }

  const selected = selectGridRows(makeRows(items));
  if (!selected || selected.rows.length < 4 || selected.rows.length > 10 || selected.columns < 4 || selected.columns > 10) {
    return { accepted: false, reason: "A complete 4-to-10 row by 4-to-10 column letter grid was not recognized inside the puzzle grid region." };
  }

  const rows = selected.rows;
  const grid = rows.map((row) => row.cells.map((cell) => cell.text));
  const gridConfidence = rows.map((row) => row.cells.map((cell) => cell.confidence));
  if (grid.some((row) => row.length !== selected.columns || row.some((letter) => !/^[A-Z]$/.test(letter)))) {
    return { accepted: false, reason: "The local OCR grid contains an invalid letter cell." };
  }
  if (gridConfidence.some((row) => row.some((confidence) => confidence < MIN_PUZZLE_OCR_CONFIDENCE))) {
    return { accepted: false, reason: "At least one OCR letter is below the local confidence threshold." };
  }

  const rowCenters = rows.map((row) => row.centerY);
  const rowSteps = rowCenters.slice(1).map((value, index) => value - rowCenters[index]);
  const rowStep = median(rowSteps);
  const columnCenters = Array.from({ length: selected.columns }, (_, col) =>
    median(rows.map((row) => centerX(row.cells[col])))
  );
  const columnSteps = columnCenters.slice(1).map((value, index) => value - columnCenters[index]);
  const columnStep = median(columnSteps);
  if (rowStep <= 0 || columnStep <= 0) return { accepted: false, reason: "OCR grid spacing could not be measured." };

  const left = columnCenters[0] - columnStep / 2;
  const right = columnCenters[columnCenters.length - 1] + columnStep / 2;
  const top = rowCenters[0] - rowStep / 2;
  const bottom = rowCenters[rowCenters.length - 1] + rowStep / 2;
  if ([left, right, top, bottom].some((value) => value < 0 || value > 1) || right <= left || bottom <= top) {
    return { accepted: false, reason: "The locally measured grid boundary is outside the screenshot." };
  }

  // Low-confidence tokens are ignored only when they are clearly outside
  // the puzzle. Any uncertain single-letter cell inside the measured grid,
  // or uncertain text that uniquely matches a grid word, invalidates local OCR.
  const lowConfidencePuzzleToken = parsedItems
    .filter((item) => item.confidence < MIN_PUZZLE_OCR_CONFIDENCE)
    .some((item) => {
      const center = { x: centerX(item), y: centerY(item) };
      return center.x >= left - columnStep * 0.25 &&
        center.x <= right + columnStep * 0.25 &&
        center.y >= top - rowStep * 0.25 &&
        center.y <= bottom + rowStep * 0.25 &&
        item.text.length === 1;
    });
  if (lowConfidencePuzzleToken) {
    return { accepted: false, reason: "A grid letter or target word has low OCR confidence; unrelated low-confidence screen text was ignored." };
  }

  const gridSourceItems = new Set(rows.flatMap((row) => row.source ? [row.source] : row.cells));
  const targetCandidates = [];
  for (const item of items) {
    if (gridSourceItems.has(item)) continue;
    const center = { x: centerX(item), y: centerY(item) };
    if (center.x > left - columnStep && center.x < right + columnStep &&
        center.y > top - rowStep * 0.35 && center.y < bottom + rowStep * 0.35) continue;
    if (item.text.length < 3) continue;
    const variants = wordVariants(item.text);
    const matches = variants.flatMap((variant) => locatePaths(grid, variant));
    const unique = new Map();
    for (const match of matches) {
      const key = [[match.startRow, match.startCol], [match.endRow, match.endCol]]
        .map(([r, c]) => r + ":" + c).sort().join("|");
      unique.set(key, match);
    }
    if (unique.size === 1) targetCandidates.push(item);
  }

  const targetRegion = selectTargetRegion(targetCandidates);
  if (!targetRegion) {
    return { accepted: false, reason: "A single, complete target-word box could not be isolated from the rest of the screen." };
  }
  const uniqueTargets = new Map();
  for (const target of targetRegion.items) {
    const previous = uniqueTargets.get(target.text);
    if (previous) return { accepted: false, reason: "The same target word appeared more than once inside the isolated target box." };
    uniqueTargets.set(target.text, target);
  }
  const targets = [...uniqueTargets.values()];
  if (targets.length < 3 || targets.length > 20) {
    return { accepted: false, reason: "The complete isolated target-word box was not recognized; picture clues require vision fallback." };
  }
  const targetBounds = targetRegion.bounds;
  const lowConfidenceTarget = parsedItems.some((item) => {
    if (item.confidence >= MIN_PUZZLE_OCR_CONFIDENCE || item.text.length < 3) return false;
    const x = centerX(item);
    const y = centerY(item);
    const inTargetBox = x >= targetBounds.left - 0.025 && x <= targetBounds.right + 0.025 &&
      y >= targetBounds.top - 0.025 && y <= targetBounds.bottom + 0.025;
    return inTargetBox && wordVariants(item.text).some((variant) => locatePaths(grid, variant).length === 1);
  });
  if (lowConfidenceTarget) {
    return { accepted: false, reason: "A target word inside the isolated target box has low OCR confidence." };
  }

  // Compare target text visibility against peer targets in the same screenshot.
  // A board-wide theme/brightness shift affects every tile, so fixed absolute
  // contrast cutoffs are unreliable. Accept a uniform active group, or a clearly
  // separated low-contrast completed cluster plus a consistent active cluster.
  const contrastValues = targets.map((target) => target.contrast).sort((a, b) => a - b);
  let splitIndex = -1;
  let largestGap = 0;
  for (let index = 0; index < contrastValues.length - 1; index += 1) {
    const gap = contrastValues[index + 1] - contrastValues[index];
    if (gap > largestGap) {
      largestGap = gap;
      splitIndex = index;
    }
  }
  const clusterSpread = (values) => {
    if (!values.length) return Infinity;
    const minimum = Math.max(5, Math.min(...values));
    return Math.max(...values) / minimum;
  };
  const lowCluster = splitIndex >= 0 ? contrastValues.slice(0, splitIndex + 1) : [];
  const highCluster = splitIndex >= 0 ? contrastValues.slice(splitIndex + 1) : [];
  const separatedClusters = lowCluster.length > 0 && highCluster.length > 0 &&
    largestGap >= 35 &&
    median(highCluster) >= Math.max(35, median(lowCluster) * 2.2) &&
    clusterSpread(lowCluster) <= 2.5 &&
    clusterSpread(highCluster) <= 1.8;
  const uniformActiveCluster = contrastValues[0] >= 35 && clusterSpread(contrastValues) <= 2.2;
  const words = [];
  const foundWords = [];
  if (separatedClusters) {
    const completedBoundary = median(lowCluster) * 1.5;
    const activeBoundary = median(highCluster) * 0.65;
    for (const target of targets) {
      if (target.contrast <= completedBoundary) foundWords.push(target.text);
      else if (target.contrast >= activeBoundary) words.push(target.text);
      else return {
        accepted: false,
        reason: "A target tile falls between the active and completed contrast groups; local classification is uncertain."
      };
    }
  } else if (uniformActiveCluster) {
    words.push(...targets.map((target) => target.text));
  } else {
    return {
      accepted: false,
      reason: "Target contrast does not form a clear active/completed grouping; local classification is uncertain."
    };
  }
  const targetContrastMedian = median(contrastValues);
  if (words.length + foundWords.length !== targets.length) {
    return { accepted: false, reason: "The local target queue could not be completely classified." };
  }

  const wordGridState = {
    mechanic: "word-search-grid",
    grid,
    gridConfidence,
    words,
    foundWords,
    gridCorners: {
      topLeft: { x: left, y: top },
      topRight: { x: right, y: top },
      bottomRight: { x: right, y: bottom },
      bottomLeft: { x: left, y: bottom }
    }
  };
  return {
    accepted: true,
    confidence: Math.min(0.97, Math.min(...gridConfidence.flat()) * 0.98),
    wordGridState,
    level: detectedLevel,
    observation: "On-device OCR recognized a complete text-target word grid and its target states.",
    diagnostics: {
      totalTokens: parsedItems.length,
      trustedPuzzleTokens: items.length,
      ignoredLowConfidenceTokens: parsedItems.filter((item) => item.confidence < MIN_PUZZLE_OCR_CONFIDENCE).length,
      puzzleConfidenceThreshold: MIN_PUZZLE_OCR_CONFIDENCE,
      targetContrastMedian: Math.round(targetContrastMedian),
      targetContrastRange: [Math.round(contrastValues[0]), Math.round(contrastValues[contrastValues.length - 1])],
      targetContrastMode: separatedClusters ? "separated-active-completed" : "uniform-active",
      isolatedRegions: {
        grid: { left, top, right, bottom, rows: selected.rows.length, columns: selected.columns },
        targetWords: { ...targetBounds, count: targets.length },
        ignoredMatchingTextCount: targetRegion.ignoredMatchingTextCount,
        screenTextOutsideRegionsIgnored: true
      }
    }
  };
}
