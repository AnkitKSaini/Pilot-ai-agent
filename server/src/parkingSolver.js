const SIZE = 6;

function validateCars(cars) {
  if (!Array.isArray(cars) || cars.length < 2 || cars.length > 12) {
    throw new Error("Provide between 2 and 12 cars.");
  }
  const ids = new Set();
  const occupied = new Set();
  for (const car of cars) {
    if (!car || typeof car.id !== "string" || !/^[A-Z0-9]{1,3}$/.test(car.id) || ids.has(car.id)) {
      throw new Error("Each car needs a unique short ID.");
    }
    ids.add(car.id);
    if (!["H", "V"].includes(car.orientation) || !Number.isInteger(car.row) || !Number.isInteger(car.col) || ![2, 3].includes(car.length)) {
      throw new Error(`Car ${car.id} has invalid position or shape.`);
    }
    if (car.row < 0 || car.col < 0 || car.row + (car.orientation === "V" ? car.length : 1) > SIZE || car.col + (car.orientation === "H" ? car.length : 1) > SIZE) {
      throw new Error(`Car ${car.id} is outside the 6×6 board.`);
    }
    for (let i = 0; i < car.length; i++) {
      const key = car.orientation === "H" ? `${car.row},${car.col + i}` : `${car.row + i},${car.col}`;
      if (occupied.has(key)) throw new Error("Cars cannot overlap.");
      occupied.add(key);
    }
  }
  const target = cars.find((car) => car.id === "X");
  if (!target || target.orientation !== "H" || target.row !== 2) {
    throw new Error('Include target car "X" horizontally on row 3 (row index 2).');
  }
}

function keyOf(positions) {
  return positions.join(",");
}

export function solveParkingPuzzle(inputCars) {
  validateCars(inputCars);
  const cars = inputCars.map((car) => ({ ...car }));
  const start = cars.map((car) => car.orientation === "H" ? car.col : car.row);
  const startKey = keyOf(start);
  const queue = [start];
  const previous = new Map([[startKey, null]]);
  const moveTo = new Map();
  let goalKey = null;

  const occupiedFor = (positions) => {
    const board = Array.from({ length: SIZE }, () => Array(SIZE).fill(null));
    cars.forEach((car, index) => {
      const pos = positions[index];
      for (let i = 0; i < car.length; i++) {
        const row = car.orientation === "H" ? car.row : pos + i;
        const col = car.orientation === "H" ? pos + i : car.col;
        board[row][col] = car.id;
      }
    });
    return board;
  };

  for (let head = 0; head < queue.length; head++) {
    const state = queue[head];
    const stateKey = keyOf(state);
    const targetIndex = cars.findIndex((car) => car.id === "X");
    if (state[targetIndex] + cars[targetIndex].length === SIZE) {
      goalKey = stateKey;
      break;
    }
    const board = occupiedFor(state);
    for (let i = 0; i < cars.length; i++) {
      const car = cars[i];
      const current = state[i];
      for (const delta of [-1, 1]) {
        let next = current + delta;
        while (next >= 0 && next + car.length <= SIZE) {
          const leadingRow = car.orientation === "H" ? car.row : (delta > 0 ? next + car.length - 1 : next);
          const leadingCol = car.orientation === "H" ? (delta > 0 ? next + car.length - 1 : next) : car.col;
          const occupant = board[leadingRow][leadingCol];
          if (occupant && occupant !== car.id) break;
          const candidate = state.slice();
          candidate[i] = next;
          const candidateKey = keyOf(candidate);
          if (!previous.has(candidateKey)) {
            previous.set(candidateKey, stateKey);
            moveTo.set(candidateKey, {
              carId: car.id,
              direction: car.orientation === "H" ? (delta > 0 ? "right" : "left") : (delta > 0 ? "down" : "up"),
              distance: Math.abs(next - current),
              from: current,
              to: next
            });
            queue.push(candidate);
          }
          next += delta;
        }
      }
    }
  }

  if (!goalKey) return { solved: false, exploredStates: previous.size, moves: [] };
  const moves = [];
  let cursor = goalKey;
  while (cursor !== startKey) {
    moves.push(moveTo.get(cursor));
    cursor = previous.get(cursor);
  }
  moves.reverse();
  return { solved: true, exploredStates: previous.size, moveCount: moves.length, moves };
}
