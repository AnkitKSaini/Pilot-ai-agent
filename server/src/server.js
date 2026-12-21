import "dotenv/config";
import express from "express";
import cors from "cors";
import mongoose from "mongoose";
import { solveParkingPuzzle } from "./parkingSolver.js";

const app = express();
const port = process.env.PORT || 5000;
const allowedOrigins = (process.env.CLIENT_ORIGIN || "http://localhost:5173")
  .split(",")
  .map((origin) => origin.trim());

app.use(cors({ origin: allowedOrigins }));
app.use(express.json({ limit: "1mb" }));

app.get("/api/health", (_req, res) => {
  res.json({
    success: true,
    service: "GAMEPILOT AI API",
    status: "online",
    database: mongoose.connection.readyState === 1 ? "connected" : "not-configured"
  });
});

app.get("/api/games", (_req, res) => {
  res.json({
    success: true,
    games: [{
      id: "parking-puzzle",
      name: "Parking & Traffic Puzzles",
      status: "playable-planner",
      description: "Interactive 6×6 parking puzzle move planning."
    }]
  });
});

app.post("/api/parking/solve", (req, res) => {
  try {
    const result = solveParkingPuzzle(req.body?.cars);
    return res.json({ success: true, ...result });
  } catch (error) {
    return res.status(400).json({
      success: false,
      message: error instanceof Error ? error.message : "Unable to solve this puzzle."
    });
  }
});

app.post("/api/waitlist", (req, res) => {
  const email = String(req.body?.email || "").trim().toLowerCase();
  if (!/^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$/.test(email)) {
    return res.status(400).json({ success: false, message: "A valid email address is required." });
  }
  return res.status(202).json({ success: true, message: "Request received. Server-side storage is not enabled yet." });
});

if (process.env.MONGODB_URI) {
  mongoose.connect(process.env.MONGODB_URI)
    .then(() => console.log("MongoDB connected"))
    .catch((error) => console.error("MongoDB connection failed:", error.message));
}

app.listen(port, "0.0.0.0", () => console.log(`GAMEPILOT AI API listening on port ${port}`));
