const MAX_DIMENSION = 12;
const MAX_VEHICLES = 24;

function assert(condition, message) {
  if (!condition) throw new Error(message);
}

export function validateBoardState(input) {
  assert(input && typeof input === "object", "Board state is missing.");
  assert(input.mechanic === "sliding-traffic", "This game mechanic is not supported by the current planner.");
  const width = Number(input.width);
  const height = Number(input.height);
  assert(Number.isInteger(width) && width >= 3 && width <= MAX_DIMENSION, "Board width is invalid.");
  assert(Number.isInteger(height) && height >= 3 && height <= MAX_DIMENSION, "Board height is invalid.");
  assert(Array.isArray(input.vehicles) && input.vehicles.length >= 2 && input.vehicles.length <= MAX_VEHICLES, "Vehicle list is invalid.");
  assert(input.exit && ["left", "right", "top", "bottom"].includes(input.exit.side), "Exit side is invalid.");
  const ids = new Set();
  const occupied = new Set();
  const vehicles = input.vehicles.map((vehicle) => {
    assert(vehicle && typeof vehicle.id === "string" && /^[A-Z0-9]{1,4}$/.test(vehicle.id) && !ids.has(vehicle.id), "Vehicle IDs must be unique short labels.");
    ids.add(vehicle.id);
    assert(["H", "V"].includes(vehicle.orientation), `Vehicle ${vehicle.id} orientation is invalid.`);
    const row = Number(vehicle.row);
    const col = Number(vehicle.col);
    const length = Number(vehicle.length);
    assert(Number.isInteger(row) && Number.isInteger(col) && Number.isInteger(length) && length >= 1 && length <= 4, `Vehicle ${vehicle.id} geometry is invalid.`);
    assert(row >= 0 && col >= 0 && row + (vehicle.orientation === "V" ? length : 1) <= height && col + (vehicle.orientation === "H" ? length : 1) <= width, `Vehicle ${vehicle.id} is outside the board.`);
    for (let i = 0; i < length; i++) {
      const r = row + (vehicle.orientation === "V" ? i : 0);
      const c = col + (vehicle.orientation === "H" ? i : 0);
      const key = r + "," + c;
      assert(!occupied.has(key), "Detected vehicles overlap; board scan must be corrected.");
      occupied.add(key);
    }
    return { id: vehicle.id, orientation: vehicle.orientation, row, col, length };
  });
  const targetId = String(input.targetId || "");
  const target = vehicles.find((vehicle) => vehicle.id === targetId);
  assert(target, "Target vehicle was not identified.");
  const exit = { side: input.exit.side, index: Number(input.exit.index) };
  assert(Number.isInteger(exit.index) && exit.index >= 0 && exit.index < (exit.side === "left" || exit.side === "right" ? height : width), "Exit position is invalid.");
  if (exit.side === "left" || exit.side === "right") {
    assert(target.orientation === "H" && target.row === exit.index, "Target vehicle does not align with the detected exit.");
  } else {
    assert(target.orientation === "V" && target.col === exit.index, "Target vehicle does not align with the detected exit.");
  }
  const corners = input.boardCorners;
  let boardCorners = null;
  if (corners && ["topLeft", "topRight", "bottomRight", "bottomLeft"].every((key) => corners[key] && Number.isFinite(corners[key].x) && Number.isFinite(corners[key].y) && corners[key].x >= 0 && corners[key].x <= 1 && corners[key].y >= 0 && corners[key].y <= 1)) {
    boardCorners = {
      topLeft: { x: corners.topLeft.x, y: corners.topLeft.y },
      topRight: { x: corners.topRight.x, y: corners.topRight.y },
      bottomRight: { x: corners.bottomRight.x, y: corners.bottomRight.y },
      bottomLeft: { x: corners.bottomLeft.x, y: corners.bottomLeft.y }
    };
  }
  const bounds = input.boardBounds;
  const validBounds = bounds && ["left", "top", "right", "bottom"].every((key) => Number.isFinite(bounds[key]) && bounds[key] >= 0 && bounds[key] <= 1) && bounds.right > bounds.left && bounds.bottom > bounds.top;
  assert(boardCorners || validBounds, "Board corners or screen bounds are missing or invalid.");
  return { width, height, vehicles, targetId, exit, boardBounds: validBounds ? bounds : null, boardCorners };
}

function stateKey(positions) {
  return positions.join(",");
}

function boardFor(vehicles, positions, width, height) {
  const board = Array.from({ length: height }, () => Array(width).fill(-1));
  vehicles.forEach((vehicle, index) => {
    const start = positions[index];
    for (let offset = 0; offset < vehicle.length; offset++) {
      const row = vehicle.orientation === "V" ? start + offset : vehicle.row;
      const col = vehicle.orientation === "H" ? start + offset : vehicle.col;
      board[row][col] = index;
    }
  });
  return board;
}

function hasExited(target, position, board, width, height, exit) {
  if (exit.side === "right") {
    for (let col = position + target.length; col < width; col++) if (board[target.row][col] !== -1) return false;
    return position + target.length === width;
  }
  if (exit.side === "left") {
    for (let col = 0; col < position; col++) if (board[target.row][col] !== -1) return false;
    return position === 0;
  }
  if (exit.side === "bottom") {
    for (let row = position + target.length; row < height; row++) if (board[row][target.col] !== -1) return false;
    return position + target.length === height;
  }
  for (let row = 0; row < position; row++) if (board[row][target.col] !== -1) return false;
  return position === 0;
}

export function planSlidingTraffic(input) {
  const state = validateBoardState(input);
  const { width, height, vehicles, targetId, exit, boardBounds } = state;
  const targetIndex = vehicles.findIndex((vehicle) => vehicle.id === targetId);
  const initial = vehicles.map((vehicle) => vehicle.orientation === "H" ? vehicle.col : vehicle.row);
  const startKey = stateKey(initial);
  const queue = [initial];
  const previous = new Map([[startKey, null]]);
  const moveByState = new Map();
  let goalKey = null;

  for (let head = 0; head < queue.length && head < 100000; head++) {
    const positions = queue[head];
    const board = boardFor(vehicles, positions, width, height);
    const target = vehicles[targetIndex];
    if (hasExited(target, positions[targetIndex], board, width, height, exit)) {
      goalKey = stateKey(positions);
      break;
    }
    for (let i = 0; i < vehicles.length; i++) {
      const vehicle = vehicles[i];
      const current = positions[i];
      const directions = [-1, 1];
      for (const delta of directions) {
        for (let next = current + delta; next >= 0 && next + vehicle.length <= (vehicle.orientation === "H" ? width : height); next += delta) {
          const leading = delta > 0 ? next + vehicle.length - 1 : next;
          const row = vehicle.orientation === "H" ? vehicle.row : leading;
          const col = vehicle.orientation === "H" ? leading : vehicle.col;
          if (board[row][col] !== -1 && board[row][col] !== i) break;
          const candidate = positions.slice();
          candidate[i] = next;
          const key = stateKey(candidate);
          if (!previous.has(key)) {
            previous.set(key, stateKey(positions));
            moveByState.set(key, { vehicleId: vehicle.id, from: current, to: next, orientation: vehicle.orientation });
            queue.push(candidate);
          }
        }
      }
    }
  }

  if (!goalKey) return { solved: false, reason: "No verified solution was found for this scanned board.", exploredStates: previous.size };
  const path = [];
  let cursor = goalKey;
  while (cursor !== startKey) {
    path.push(moveByState.get(cursor));
    cursor = previous.get(cursor);
  }
  path.reverse();
  const first = path[0];
  const vehicle = vehicles.find((item) => item.id === first.vehicleId);
  const fromRow = vehicle.orientation === "H" ? vehicle.row : first.from + vehicle.length / 2 - 0.5;
  const fromCol = vehicle.orientation === "H" ? first.from + vehicle.length / 2 - 0.5 : vehicle.col;
  const toRow = vehicle.orientation === "H" ? vehicle.row : first.to + vehicle.length / 2 - 0.5;
  const toCol = vehicle.orientation === "H" ? first.to + vehicle.length / 2 - 0.5 : vehicle.col;
  const center = (row, col) => {
    const u = (col + 0.5) / width;
    const v = (row + 0.5) / height;
    if (state.boardCorners) {
      const { topLeft: tl, topRight: tr, bottomRight: br, bottomLeft: bl } = state.boardCorners;
      return {
        x: (1 - u) * (1 - v) * tl.x + u * (1 - v) * tr.x + u * v * br.x + (1 - u) * v * bl.x,
        y: (1 - u) * (1 - v) * tl.y + u * (1 - v) * tr.y + u * v * br.y + (1 - u) * v * bl.y
      };
    }
    const bounds = state.boardBounds;
    return {
      x: bounds.left + u * (bounds.right - bounds.left),
      y: bounds.top + v * (bounds.bottom - bounds.top)
    };
  };
  const from = center(fromRow, fromCol);
  const to = center(toRow, toCol);
  return {
    solved: true,
    exploredStates: previous.size,
    totalMoves: path.length,
    firstMove: first,
    action: { type: "swipe", startX: from.x, startY: from.y, endX: to.x, endY: to.y },
    plan: path
  };
}
