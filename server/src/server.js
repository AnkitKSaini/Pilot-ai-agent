import "dotenv/config";
import express from "express";
import cors from "cors";
import mongoose from "mongoose";

const app = express();
const port = process.env.PORT || 5000;

app.use(cors({ origin: process.env.CLIENT_ORIGIN?.split(",") || "http://localhost:5173" }));
app.use(express.json({ limit: "1mb" }));

app.get("/api/health", (_req, res) => {
  res.json({ success: true, service: "GAMEPILOT AI API", status: "online", database: mongoose.connection.readyState === 1 ? "connected" : "not-configured" });
});

app.get("/api/games", (_req, res) => {
  res.json({
    success: true,
    games: [
      { id: "parking-puzzle", name: "Parking & Traffic Puzzles", status: "prototype", description: "Initial focus for visual puzzle understanding and move planning." }
    ]
  });
});

app.post("/api/waitlist", (req, res) => {
  const email = String(req.body?.email || "").trim().toLowerCase();
  if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) {
    return res.status(400).json({ success: false, message: "A valid email address is required." });
  }
  // Persistence and email delivery will be added with a database and email provider.
  return res.status(202).json({ success: true, message: "Request received. Server-side storage is not enabled yet." });
});

if (process.env.MONGODB_URI) {
  mongoose.connect(process.env.MONGODB_URI)
    .then(() => console.log("MongoDB connected"))
    .catch((error) => console.error("MongoDB connection failed:", error.message));
}

app.listen(port, () => console.log(`GAMEPILOT AI API listening on port ${port}`));