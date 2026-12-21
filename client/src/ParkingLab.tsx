import { useState } from "react";
import { BrainCircuit, LoaderCircle, RotateCcw, Sparkles } from "lucide-react";

type Car = {
  id: string;
  row: number;
  col: number;
  length: number;
  orientation: "H" | "V";
};

type Move = {
  carId: string;
  direction: "left" | "right" | "up" | "down";
  distance: number;
};

const starterCars: Car[] = [
  { id: "X", row: 2, col: 0, length: 2, orientation: "H" },
  { id: "A", row: 0, col: 0, length: 2, orientation: "V" },
  { id: "B", row: 1, col: 2, length: 2, orientation: "V" },
  { id: "C", row: 0, col: 3, length: 2, orientation: "V" },
  { id: "D", row: 3, col: 0, length: 2, orientation: "H" },
  { id: "E", row: 4, col: 1, length: 2, orientation: "H" },
  { id: "F", row: 5, col: 3, length: 2, orientation: "H" },
  { id: "G", row: 3, col: 4, length: 2, orientation: "V" },
  { id: "H", row: 0, col: 5, length: 2, orientation: "V" }
];

const API_URL = (import.meta.env.VITE_API_URL || "https://gamepilot-ai-api.onrender.com").replace(/\/$/, "");

export default function ParkingLab() {
  const [cars, setCars] = useState<Car[]>(starterCars);
  const [moves, setMoves] = useState<Move[]>([]);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState("");
  const [solved, setSolved] = useState(false);

  async function solve() {
    setBusy(true);
    setMessage("");
    setMoves([]);
    setSolved(false);
    try {
      const response = await fetch(`${API_URL}/api/parking/solve`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ cars })
      });
      const data = await response.json();
      if (!response.ok || !data.success) throw new Error(data.message || "Could not solve this board.");
      setMoves(data.moves || []);
      setSolved(Boolean(data.solved));
      setMessage(data.solved
        ? `Plan found: ${data.moveCount} moves explored across ${data.exploredStates} board states.`
        : "No solution found for this board.");
    } catch (error) {
      setMessage(error instanceof Error ? error.message : "Could not reach the GAMEPILOT API.");
    } finally {
      setBusy(false);
    }
  }

  function reset() {
    setCars(starterCars);
    setMoves([]);
    setMessage("");
    setSolved(false);
  }

  const cells = Array.from({ length: 36 }, (_, index) => {
    const row = Math.floor(index / 6);
    const col = index % 6;
    const car = cars.find((item) => item.orientation === "H"
      ? item.row === row && col >= item.col && col < item.col + item.length
      : item.col === col && row >= item.row && row < item.row + item.length);
    return { row, col, car };
  });

  return <section className="parking-lab-section wrap" id="parking-lab">
    <div className="parking-lab-heading">
      <div><div className="eyebrow">TRY THE FIRST AI PLANNER</div><h2>Parking puzzle <span>lab.</span></h2><p>Run a real search algorithm against this sample 6×6 traffic puzzle. The red car needs a clear path to the exit.</p></div>
      <div className="planner-tag"><BrainCircuit size={17}/> BFS MOVE PLANNER</div>
    </div>
    <div className="parking-lab-card">
      <div className="parking-board-live">
        <div className="board-exit">EXIT <span>→</span></div>
        <div className="board-grid">
          {cells.map(({ row, col, car }) => <div
            className={`board-cell ${car ? `occupied car-${car.id.toLowerCase()}` : ""} ${row === 2 && col === 5 ? "exit-cell" : ""}`}
            key={`${row}-${col}`}
          >{car && (car.orientation === "H" ? col === car.col : row === car.row) ? <span>{car.id}</span> : null}</div>)}
        </div>
        <div className="board-legend"><span><i className="legend-target"/> Target car</span><span><i className="legend-other"/> Other vehicles</span></div>
      </div>
      <div className="planner-output">
        <div className="planner-output-top"><span><Sparkles size={16}/> AI MOVE ANALYSIS</span><span className="planner-state">{busy ? "ANALYSING" : solved ? "SOLUTION READY" : "READY"}</span></div>
        <h3>{solved ? "Your escape route is ready." : "Find the way out."}</h3>
        <p className="planner-description">The planner explores legal vehicle movements and searches for a sequence that clears the target car's exit lane.</p>
        <div className="move-list">
          {moves.length ? moves.map((move, index) => <div className="move-row" key={`${move.carId}-${index}`}><span className="move-index">{String(index + 1).padStart(2, "0")}</span><b>Move car {move.carId}</b><span>{move.direction} · {move.distance} {move.distance === 1 ? "cell" : "cells"}</span></div>) : <div className="move-empty">{busy ? <LoaderCircle className="spin" size={20}/> : "Your move sequence will appear here."}</div>}
        </div>
        {message && <div className={solved ? "planner-message success" : "planner-message"}>{message}</div>}
        <div className="planner-actions"><button className="button button-primary" onClick={solve} disabled={busy}>{busy ? <LoaderCircle className="spin" size={16}/> : <BrainCircuit size={16}/>} {busy ? "Thinking..." : "Solve this puzzle"}</button><button className="planner-reset" onClick={reset} disabled={busy}><RotateCcw size={15}/> Reset</button></div>
        <small className="planner-disclaimer">Prototype: this solves the included structured puzzle board. It does not yet read or control the installed Android game.</small>
      </div>
    </div>
  </section>;
}
