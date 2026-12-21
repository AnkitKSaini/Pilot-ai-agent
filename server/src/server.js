import "dotenv/config";
import express from "express";
import cors from "cors";
import mongoose from "mongoose";
import { solveParkingPuzzle } from "./parkingSolver.js";
import { planSlidingTraffic } from "./gameDecisionEngine.js";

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
  decisionEngine: "adaptive-board-planner-v1",
  database: mongoose.connection.readyState === 1 ? "connected" : "not-configured"
}));

app.get("/api/games", (_req, res) => res.json({
  success: true,
  games: [
    { id: "car-park-3d", name: "Car Park 3D", status: "adaptive-vision-planner" },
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
    const model = process.env.GEMINI_MODEL || "gemini-3.5-flash-lite";
    const endpoint = "https://generativelanguage.googleapis.com/v1beta/models/" + model +
      ":generateContent?key=" + encodeURIComponent(apiKey);
    const response = await fetch(endpoint, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        contents: [{ parts: [
          { text: [
            "You are GAMEPILOT AI. Inspect this screenshot from the Android game Car Park 3D.",
            "First classify the screen. Menus, ads, loading screens and companion-app screens are not active gameplay.",
            "Identify the actual puzzle mechanic. Use mechanic='sliding-traffic' only when vehicles occupy fixed grid lanes and can slide only along their own orientation. If the game uses another mechanic or the screenshot is unclear, set mechanic='unsupported'. Never force a Rush Hour interpretation.",
            "For sliding-traffic gameplay, reconstruct the logical grid from the visible board, even if the board is shown in an isometric or perspective view. Do not assume the screen is axis-aligned. Identify the four OUTER corners of the playable grid, excluding decorative frame and shadows.",
            "Return boardCorners as normalized full-screen coordinates from 0 to 1: {topLeft:{x,y},topRight:{x,y},bottomRight:{x,y},bottomLeft:{x,y}}. The points must follow the board's visual quadrilateral in clockwise order. Use these corners to map logical cell centers to the screenshot.",
            "Detect width and height in logical cells. For each vehicle, identify a unique short uppercase/digit id, orientation H or V along the logical grid axes, zero-based row and col of its first logical cell, and length in cells. Identify targetId and exit side left/right/top/bottom with zero-based exit index in logical grid coordinates.",
            "Board state shape: {mechanic:'sliding-traffic',width:number,height:number,vehicles:[{id:string,orientation:'H'|'V',row:number,col:number,length:number}],targetId:string,exit:{side:string,index:number},boardCorners:{topLeft:{x:number,y:number},topRight:{x:number,y:number},bottomRight:{x:number,y:number},bottomLeft:{x:number,y:number}}}. boardBounds may also be included as normalized {left,top,right,bottom}, but boardCorners are preferred for perspective boards.",
            "Do not infer a vehicle hidden behind another object. Do not guess partially occluded cell positions, vehicle lengths, the target, or the exit. If any vehicle cannot be located unambiguously, return boardState:null and explain the specific ambiguity in observation.",
            "Before returning boardState, check that every vehicle fits completely inside the logical grid, no two vehicles overlap, each vehicle occupies one straight row or column, and the target aligns with the exit. If any check cannot be made visually, return null.",
            "Do not return screen swipe coordinates. The server validates the board and computes legal moves with its deterministic planner.",
            "Return exactly one JSON object: {isGameScreen:boolean,level:string|null,observation:string,confidence:number,boardState:object|null}. Confidence must reflect visual certainty, not optimism. Use confidence >= 0.78 only when the grid, all vehicle geometry, target, exit and board corners are clearly visible. If any required detail is uncertain, set boardState to null.",
            "A human must confirm every suggested move. Do not invent missing cells, vehicles, exits, or game rules."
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

    const confidence = Number.isFinite(analysis.confidence) ? Math.max(0, Math.min(1, analysis.confidence)) : 0;
    const base = {
      success: true,
      isGameScreen: analysis.isGameScreen === true,
      level: analysis.level == null ? null : String(analysis.level).slice(0, 40),
      observation: String(analysis.observation || "No clear observation."),
      confidence,
      action: { type: "none" },
      requiresConfirmation: true,
      planner: { status: "not-run" }
    };

    if (!base.isGameScreen) {
      return res.json({ ...base, planner: { status: "waiting", reason: "No active gameplay screen was detected." } });
    }
    if (confidence < 0.78 || !analysis.boardState) {
      return res.json({ ...base, planner: { status: "needs-clearer-scan", reason: "The board could not be read with enough confidence. No gesture will be suggested." } });
    }

    try {
      const plan = planSlidingTraffic(analysis.boardState);
      if (!plan.solved || !plan.action) {
        return res.json({ ...base, planner: { status: "no-verified-plan", reason: plan.reason || "No verified route to the exit was found.", exploredStates: plan.exploredStates || 0 } });
      }
      return res.json({
        ...base,
        action: plan.action,
        planner: {
          status: "planned",
          totalMoves: plan.totalMoves,
          exploredStates: plan.exploredStates,
          firstMove: plan.firstMove
        }
      });
    } catch (error) {
      return res.json({
        ...base,
        planner: { status: "board-rejected", reason: error instanceof Error ? error.message : "Board validation failed." }
      });
    }
  } catch (error) {
    console.error("Game analysis failed:", error);
    return res.status(502).json({ success: false, message: "Game screenshot analysis failed. Please try again." });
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
app.listen(port, "0.0.0.0", () => console.log("GAMEPILOT AI API listening on port " + port));
