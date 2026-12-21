import "dotenv/config";
import express from "express";
import cors from "cors";
import mongoose from "mongoose";
import { solveParkingPuzzle } from "./parkingSolver.js";

const app = express();
const port = process.env.PORT || 5000;
const allowedOrigins = (process.env.CLIENT_ORIGIN || "http://localhost:5173").split(",").map((origin) => origin.trim());
app.use(cors({ origin: allowedOrigins }));
app.use(express.json({ limit: "10mb" }));

app.get("/api/health", (_req, res) => res.json({
  success: true,
  service: "GAMEPILOT AI API",
  status: "online",
  visionConfigured: Boolean(process.env.GEMINI_API_KEY),
  database: mongoose.connection.readyState === 1 ? "connected" : "not-configured"
}));

app.get("/api/games", (_req, res) => res.json({
  success: true,
  games: [
    { id: "car-park-3d", name: "Car Park 3D", status: "vision-assisted-prototype" },
    { id: "parking-puzzle", name: "Parking & Traffic Puzzles", status: "playable-planner" }
  ]
}));

app.post("/api/parking/solve", (req, res) => {
  try {
    return res.json({ success: true, ...solveParkingPuzzle(req.body?.cars) });
  } catch (error) {
    return res.status(400).json({ success: false, message: error instanceof Error ? error.message : "Unable to solve this puzzle." });
  }
});

app.post("/api/game/analyze", async (req, res) => {
  const apiKey = process.env.GEMINI_API_KEY;
  if (!apiKey) return res.status(503).json({
    success: false,
    code: "VISION_NOT_CONFIGURED",
    message: "Game vision is not configured. Add GEMINI_API_KEY to the Render service environment."
  });

  const imageBase64 = String(req.body?.imageBase64 || "");
  const mimeType = String(req.body?.mimeType || "image/png");
  if (!imageBase64 || imageBase64.length > 8_500_000 || !["image/png", "image/jpeg", "image/webp"].includes(mimeType)) {
    return res.status(400).json({ success: false, message: "A valid PNG, JPEG, or WebP screenshot under 6 MB is required." });
  }

  try {
    const model = process.env.GEMINI_MODEL || "gemini-2.5-flash";
    const endpoint = "https://generativelanguage.googleapis.com/v1beta/models/" + model +
      ":generateContent?key=" + encodeURIComponent(apiKey);
    const response = await fetch(endpoint, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        contents: [{ parts: [
          { text: [
            "You are GAMEPILOT AI analyzing a screenshot from Android game Car Park 3D.",
            "Decide whether this is clearly active gameplay, not a menu, ad, loading screen, or companion app.",
            "Only propose a move if you can confidently identify a movable vehicle and a legal destination from visible evidence.",
            "Return exactly one JSON object with keys isGameScreen (boolean), observation (short string), confidence (0..1), action (object).",
            "action must be {type:'swipe', startX:number, startY:number, endX:number, endY:number} using normalized full-screen coordinates 0..1, or {type:'none'}.",
            "Coordinates describe a short drag on the vehicle in its intended direction. Do not guess if rules or board are unclear.",
            "A human will confirm before the phone performs the gesture."
          ].join(" ") },
          { inline_data: { mime_type: mimeType, data: imageBase64 } }
        ] }],
        generationConfig: { temperature: 0.1, responseMimeType: "application/json" }
      })
    });

    const payload = await response.json();
    if (!response.ok) {
      console.error("Gemini vision request failed:", payload?.error?.message || response.status);
      return res.status(502).json({ success: false, message: "The vision provider could not analyze this screenshot." });
    }
    const rawText = payload?.candidates?.[0]?.content?.parts?.map((part) => part.text || "").join("").trim();
    if (!rawText) return res.status(502).json({ success: false, message: "The vision model returned no analysis." });

    let analysis;
    try { analysis = JSON.parse(rawText); }
    catch { return res.status(502).json({ success: false, message: "The vision model returned an unreadable result." }); }

    const action = analysis.action || { type: "none" };
    const validSwipe = action.type === "swipe" &&
      ["startX", "startY", "endX", "endY"].every((key) => Number.isFinite(action[key]) && action[key] >= 0 && action[key] <= 1);

    return res.json({
      success: true,
      isGameScreen: analysis.isGameScreen === true,
      observation: String(analysis.observation || "No clear observation."),
      confidence: Number.isFinite(analysis.confidence) ? Math.max(0, Math.min(1, analysis.confidence)) : 0,
      action: validSwipe && analysis.isGameScreen === true
        ? { type: "swipe", startX: action.startX, startY: action.startY, endX: action.endX, endY: action.endY }
        : { type: "none" },
      requiresConfirmation: true
    });
  } catch (error) {
    console.error("Game analysis failed:", error);
    return res.status(502).json({ success: false, message: "Game screenshot analysis failed. Please try again." });
  }
});

app.post("/api/waitlist", (req, res) => {
  const email = String(req.body?.email || "").trim().toLowerCase();
  if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) {
    return res.status(400).json({ success: false, message: "A valid email address is required." });
  }
  return res.status(202).json({ success: true, message: "Request received. Server-side storage is not enabled yet." });
});

if (process.env.MONGODB_URI) {
  mongoose.connect(process.env.MONGODB_URI)
    .then(() => console.log("MongoDB connected"))
    .catch((error) => console.error("MongoDB connection failed:", error.message));
}
app.listen(port, "0.0.0.0", () => console.log("GAMEPILOT AI API listening on port " + port));
