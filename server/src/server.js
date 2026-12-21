import "dotenv/config";
import { randomBytes, randomInt, createHash } from "node:crypto";
import express from "express";
import cors from "cors";
import mongoose from "mongoose";
import { solveParkingPuzzle } from "./parkingSolver.js";
import { planSlidingTraffic, validateBoardState } from "./gameDecisionEngine.js";

const app = express();
app.set("trust proxy", 1);
const port = process.env.PORT || 5000;
const allowedOrigins = (process.env.CLIENT_ORIGIN || "http://localhost:5173").split(",").map((origin) => origin.trim());
const previewOrigins = [
  "https://gamepilot-ai-git-feature-website-a-e9c47f-ankitksainis-projects.vercel.app"
];
app.use(cors({
  origin(origin, callback) {
    if (!origin || allowedOrigins.includes(origin) || previewOrigins.includes(origin)) return callback(null, true);
    return callback(new Error("Origin not allowed by GAMEPILOT API."));
  }
}));
app.use(express.json({ limit: "24mb" }));

app.get("/api/health", (_req, res) => res.json({
  success: true,
  service: "GAMEPILOT AI API",
  status: "online",
  visionConfigured: Boolean(process.env.GEMINI_API_KEY),
  decisionEngine: "adaptive-board-planner-v1",
  visionMode: "multi-frame-scan-v1",
  autonomousProtocol: "verified-next-move-v1",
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

  const autonomousRequested = req.body?.autonomousMode === true;
  const submittedFrames = Array.isArray(req.body?.frames) ? req.body.frames : [{
    imageBase64: req.body?.imageBase64,
    mimeType: req.body?.mimeType || "image/png"
  }];
  const frames = submittedFrames.slice(0, 5).map((frame) => ({
    imageBase64: String(frame?.imageBase64 || ""),
    mimeType: String(frame?.mimeType || "image/jpeg")
  }));
  if (frames.length < 1 || frames.some((frame) => !frame.imageBase64 || frame.imageBase64.length > 4_000_000 || !["image/png", "image/jpeg", "image/webp"].includes(frame.mimeType)) || frames.reduce((total, frame) => total + frame.imageBase64.length, 0) > 18_000_000) {
    return res.status(400).json({ success: false, message: "One to five valid screenshots are required. Each frame must be at most 4 MB and the combined image payload must be at most 18 MB." });
  }

  try {
    const model = process.env.GEMINI_MODEL || "gemini-3.5-flash-lite";
    const endpoint = "https://generativelanguage.googleapis.com/v1beta/models/" + model +
      ":generateContent?key=" + encodeURIComponent(apiKey);
    const frameParts = frames.flatMap((frame, index) => [
      { text: "SCREEN FRAME " + (index + 1) + " of " + frames.length + " (captured sequentially; same gameplay session)." },
      { inline_data: { mime_type: frame.mimeType, data: frame.imageBase64 } }
    ]);
    const response = await fetch(endpoint, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        contents: [{ parts: [
          { text: [
            "You are GAMEPILOT AI. Analyze these sequential screenshots from one Car Park 3D session as a multi-frame scan.",
            "Use all frames together. They may reveal vehicle edges or cells obscured in one frame. Do not assume motion between frames means a vehicle changed position; only combine evidence when the board state is consistent.",
            "Inspect every frame independently and classify what is visible. Menus, reward popups, loading screens, Android Game Booster banners and companion-app screens are not active gameplay. Detect advertisements separately as gamePhase='ad' and isAdScreen=true. For an ad, identify adCloseButton only when a clearly visible close X control is present; never identify or tap the ad creative, install button, play button, learn-more button, or any other ad content. Return normalized full-screen center x,y and adCloseConfidence from 0 to 1. If the close control is absent or ambiguous, return adCloseButton=null. Select the clearest frame that visibly shows the actual Car Park 3D puzzle board. Use other frames only to cross-check details that are visible and consistent. Never treat an obstructed frame as proof of hidden cells. If no frame clearly shows active gameplay because overlays or other content obscure the board, set isGameScreen=false, boardState=null, and explain that no unobstructed gameplay frame was found.",
            "Identify the actual puzzle mechanic. Use mechanic='sliding-traffic' only when vehicles occupy fixed grid lanes and can slide only along their own orientation. If another mechanic is used or unclear, set mechanic='unsupported'. Never force a Rush Hour interpretation.",
            "For sliding-traffic gameplay, reconstruct the logical grid from the visible board, including isometric or perspective views. Identify the four outer corners of the playable grid, excluding frame and shadows.",
            "Return boardCorners as normalized full-screen coordinates from 0 to 1: {topLeft:{x,y},topRight:{x,y},bottomRight:{x,y},bottomLeft:{x,y}} in clockwise order.",
            "Detect width and height in logical cells. Each vehicle needs a unique short uppercase/digit id, orientation H or V along logical grid axes, zero-based row and col of first cell, and length in cells. Identify targetId and exit side left/right/top/bottom with zero-based exit index.",
            "Board state shape: {mechanic:'sliding-traffic',width:number,height:number,vehicles:[{id:string,orientation:'H'|'V',row:number,col:number,length:number}],targetId:string,exit:{side:string,index:number},boardCorners:{topLeft:{x:number,y:number},topRight:{x:number,y:number},bottomRight:{x:number,y:number},bottomLeft:{x:number,y:number}}}. boardBounds may also be included.",
            "Never guess occluded vehicles or cells. Cross-check each vehicle across all frames. If an object remains obscured or any required geometry, target, exit, or corner is uncertain, return boardState:null and state the exact ambiguity.",
            "Check that every vehicle fits inside the grid, no vehicles overlap, each occupies one straight row or column, and target aligns with exit. Do not return swipe coordinates.",
            "Return exactly one JSON object: {isGameScreen:boolean,gamePhase:string,level:string|null,observation:string,confidence:number,isAdScreen:boolean,adCloseButton:{x:number,y:number}|null,adCloseConfidence:number,boardState:object|null,nextLevelButton:{x:number,y:number}|null}. gamePhase must be one of gameplay, level-complete, level-failed, loading, ad, menu, overlay, unknown. For an advertisement set gamePhase='ad' and isAdScreen=true. Return adCloseButton only for an unmistakable close X control; do not return any coordinate on the ad itself. Set level-complete only when an unmistakable victory/level-cleared screen is visible. If a clearly labeled next-level/continue button is visible on that victory screen, return its center as normalized full-screen x,y from 0 to 1; otherwise nextLevelButton=null. Never return a button coordinate from an ad, purchase, reward, or system overlay. Set isGameScreen=true only for actual game gameplay or a verified in-game completion screen. Confidence >= 0.78 for board parsing only if all required board details are clear. If all frames are obstructed, return isGameScreen=false and boardState=null.",
            "Do not execute actions. Return only verified visual state and a deterministic plan. The Android client enforces user-authorized manual or autonomous execution. Never invent missing cells, vehicles, exits, or game rules."
          ].join(" ") },
          ...frameParts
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
      gamePhase: ["gameplay", "level-complete", "level-failed", "loading", "ad", "menu", "overlay", "unknown"].includes(analysis.gamePhase) ? analysis.gamePhase : "unknown",
      isAdScreen: analysis.isAdScreen === true || analysis.gamePhase === "ad",
      adCloseButton: analysis.adCloseButton && Number.isFinite(analysis.adCloseButton.x) && Number.isFinite(analysis.adCloseButton.y) && analysis.adCloseButton.x >= 0 && analysis.adCloseButton.x <= 1 && analysis.adCloseButton.y >= 0 && analysis.adCloseButton.y <= 1 ? { x: analysis.adCloseButton.x, y: analysis.adCloseButton.y } : null,
      adCloseConfidence: Number.isFinite(analysis.adCloseConfidence) ? Math.max(0, Math.min(1, analysis.adCloseConfidence)) : 0,
      nextLevelButton: analysis.nextLevelButton && Number.isFinite(analysis.nextLevelButton.x) && Number.isFinite(analysis.nextLevelButton.y) && analysis.nextLevelButton.x >= 0 && analysis.nextLevelButton.x <= 1 && analysis.nextLevelButton.y >= 0 && analysis.nextLevelButton.y <= 1 ? { x: analysis.nextLevelButton.x, y: analysis.nextLevelButton.y } : null,
      level: analysis.level == null ? null : String(analysis.level).slice(0, 40),
      observation: String(analysis.observation || "No clear observation."),
      confidence,
      action: { type: "none" },
      requiresConfirmation: !autonomousRequested,
      verification: { status: "not-required" },
      planner: { status: "not-run", framesAnalyzed: frames.length }
    };

    if (base.isAdScreen || base.gamePhase === "ad") {
      return res.json({ ...base, planner: { status: "ad-waiting", reason: "An advertisement is visible. Wait for a clearly verified close control; no ad content will be clicked.", framesAnalyzed: frames.length } });
    }
    if (base.gamePhase === "level-complete") {
      return res.json({ ...base, planner: { status: "level-complete", reason: "A level completion screen was detected. The Android client may tap only the clearly identified in-game next-level button.", framesAnalyzed: frames.length } });
    }
    if (base.gamePhase === "level-failed") {
      return res.json({ ...base, planner: { status: "level-failed", reason: "The game appears to show a failed or retry screen. No automatic retry will be performed.", framesAnalyzed: frames.length } });
    }
    if (!base.isGameScreen) {
      return res.json({ ...base, planner: { status: "waiting", reason: "No unobstructed active gameplay frame was detected. The board may be covered by a system overlay, loading screen, menu, or popup. No move will be suggested.", framesAnalyzed: frames.length } });
    }
    if (confidence < 0.78 || !analysis.boardState) {
      return res.json({ ...base, planner: { status: "needs-clearer-scan", reason: "The board could not be read with enough confidence. No gesture will be suggested.", framesAnalyzed: frames.length } });
    }

    try {
      const validatedBoard = validateBoardState(analysis.boardState);
      const expectedMove = req.body?.expectedMove;
      let verification = { status: "not-required" };

      if (expectedMove != null) {
        const orientation = expectedMove.orientation;
        const expectedRow = Number(expectedMove.row);
        const expectedCol = Number(expectedMove.col);
        const expectedLength = Number(expectedMove.length);
        const validExpectedMove =
          ["H", "V"].includes(orientation) &&
          Number.isInteger(expectedRow) &&
          Number.isInteger(expectedCol) &&
          Number.isInteger(expectedLength) &&
          expectedLength >= 1 &&
          expectedLength <= 4;

        if (!validExpectedMove) {
          return res.json({
            ...base,
            verification: { status: "rejected", reason: "The previous action verification data was invalid." },
            planner: { status: "verification-rejected", framesAnalyzed: frames.length }
          });
        }

        const observedMove = validatedBoard.vehicles.some((vehicle) =>
          vehicle.orientation === orientation &&
          vehicle.row === expectedRow &&
          vehicle.col === expectedCol &&
          vehicle.length === expectedLength
        );

        if (!observedMove) {
          return res.json({
            ...base,
            verification: {
              status: "failed",
              reason: "The latest board scan does not show the expected result of the previous move. Autonomous execution must stop for a fresh assessment."
            },
            planner: { status: "verification-failed", framesAnalyzed: frames.length }
          });
        }
        verification = { status: "passed" };
      }

      const plan = planSlidingTraffic(validatedBoard);
      if (!plan.solved || !plan.action) {
        return res.json({ ...base, verification, planner: { status: "no-verified-plan", reason: plan.reason || "No verified route to the exit was found.", exploredStates: plan.exploredStates || 0, framesAnalyzed: frames.length } });
      }

      const movedVehicle = validatedBoard.vehicles.find((vehicle) => vehicle.id === plan.firstMove.vehicleId);
      const expectedNextMove = {
        orientation: movedVehicle.orientation,
        row: movedVehicle.orientation === "H" ? movedVehicle.row : plan.firstMove.to,
        col: movedVehicle.orientation === "H" ? plan.firstMove.to : movedVehicle.col,
        length: movedVehicle.length
      };

      return res.json({
        ...base,
        verification,
        action: plan.action,
        expectedMove: expectedNextMove,
        planner: {
          status: "planned",
          totalMoves: plan.totalMoves,
          exploredStates: plan.exploredStates,
          firstMove: plan.firstMove,
          framesAnalyzed: frames.length
        }
      });
    } catch (error) {
      return res.json({
        ...base,
        planner: { status: "board-rejected", reason: error instanceof Error ? error.message : "Board validation failed.", framesAnalyzed: frames.length }
      });
    }
  } catch (error) {
    console.error("Game analysis failed:", error);
    return res.status(502).json({ success: false, message: "Game screenshot analysis failed. Please try again." });
  }
});


const deviceSessions = new Map();
const PAIRING_CODE_TTL_MS = 5 * 60 * 1000;
const DEVICE_SESSION_TTL_MS = 12 * 60 * 60 * 1000;
const DEVICE_ONLINE_WINDOW_MS = 35 * 1000;

function hashSecret(value) {
  return createHash("sha256").update(String(value)).digest("hex");
}

function cleanExpiredDeviceSessions() {
  const now = Date.now();
  for (const [id, session] of deviceSessions) {
    if (session.expiresAt <= now) deviceSessions.delete(id);
  }
}

const pairingIpAttempts = new Map();

function limitPairingAttempts(req, res, next) {
  const key = String(req.ip || req.socket.remoteAddress || "unknown");
  const now = Date.now();
  let bucket = pairingIpAttempts.get(key);
  if (!bucket || bucket.resetAt <= now) {
    bucket = { count: 0, resetAt: now + 10 * 60 * 1000 };
    pairingIpAttempts.set(key, bucket);
  }
  if (bucket.count >= 5) {
    return res.status(429).json({ success: false, message: "Too many pairing attempts. Wait ten minutes and generate a new code." });
  }
  bucket.count += 1;
  return next();
}

function findDeviceSession(req, tokenField) {
  const authorization = String(req.headers.authorization || "");
  const token = authorization.startsWith("Bearer ") ? authorization.slice(7).trim() : "";
  if (!token) return null;
  const tokenHash = hashSecret(token);
  for (const session of deviceSessions.values()) {
    if (session[tokenField] === tokenHash && session.expiresAt > Date.now()) return session;
  }
  return null;
}

app.post("/api/device/pairing", (_req, res) => {
  cleanExpiredDeviceSessions();
  const sessionId = randomBytes(16).toString("hex");
  let pairingCode = "";
  do {
    pairingCode = String(randomInt(100000, 1000000));
  } while ([...deviceSessions.values()].some((session) => session.pairingCodeHash === hashSecret(pairingCode) && session.pairingExpiresAt > Date.now()));

  const webToken = randomBytes(32).toString("hex");
  const now = Date.now();
  const session = {
    id: sessionId,
    pairingCodeHash: hashSecret(pairingCode),
    pairingExpiresAt: now + PAIRING_CODE_TTL_MS,
    pairingAttempts: 0,
    webTokenHash: hashSecret(webToken),
    deviceTokenHash: null,
    createdAt: now,
    lastSeenAt: null,
    deviceInfo: null,
    pendingCommand: null,
    lastEvent: null,
    expiresAt: now + DEVICE_SESSION_TTL_MS
  };
  deviceSessions.set(sessionId, session);
  return res.status(201).json({
    success: true,
    sessionId,
    pairingCode,
    webToken,
    pairingExpiresAt: new Date(session.pairingExpiresAt).toISOString(),
    expiresAt: new Date(session.expiresAt).toISOString()
  });
});

app.post("/api/device/pair", limitPairingAttempts, (req, res) => {
  cleanExpiredDeviceSessions();
  const code = String(req.body?.pairingCode || "").replace(/\s/g, "");
  if (!/^\d{6}$/.test(code)) {
    return res.status(400).json({ success: false, message: "Enter the six-digit pairing code shown on the GAMEPILOT website." });
  }

  const now = Date.now();
  const session = [...deviceSessions.values()].find((item) =>
    item.deviceTokenHash === null &&
    item.pairingExpiresAt > now &&
    item.pairingAttempts < 5 &&
    item.pairingCodeHash === hashSecret(code)
  );
  if (!session) {
    return res.status(401).json({ success: false, message: "Pairing code is invalid, expired, or has reached its attempt limit. Generate a new code on the website." });
  }

  const deviceToken = randomBytes(32).toString("hex");
  session.deviceTokenHash = hashSecret(deviceToken);
  session.pairingCodeHash = null;
  session.pairingExpiresAt = 0;
  session.lastSeenAt = now;
  session.lastEvent = { type: "device-paired", message: "Android companion connected.", at: now };
  return res.status(200).json({
    success: true,
    sessionId: session.id,
    deviceToken,
    expiresAt: new Date(session.expiresAt).toISOString()
  });
});

app.get("/api/device/session", (req, res) => {
  cleanExpiredDeviceSessions();
  const session = findDeviceSession(req, "webTokenHash");
  if (!session) return res.status(401).json({ success: false, message: "This website session is invalid or expired. Pair the Android companion again." });
  const online = Boolean(session.lastSeenAt && Date.now() - session.lastSeenAt <= DEVICE_ONLINE_WINDOW_MS);
  return res.json({
    success: true,
    session: {
      id: session.id,
      status: session.deviceTokenHash ? (online ? "online" : "offline") : "waiting-for-device",
      paired: Boolean(session.deviceTokenHash),
      lastSeenAt: session.lastSeenAt ? new Date(session.lastSeenAt).toISOString() : null,
      deviceInfo: session.deviceInfo,
      lastEvent: session.lastEvent ? { ...session.lastEvent, at: new Date(session.lastEvent.at).toISOString() } : null,
      expiresAt: new Date(session.expiresAt).toISOString()
    }
  });
});

app.post("/api/device/heartbeat", (req, res) => {
  cleanExpiredDeviceSessions();
  const session = findDeviceSession(req, "deviceTokenHash");
  if (!session) return res.status(401).json({ success: false, message: "Device session expired. Pair the companion again." });
  const appVersion = String(req.body?.appVersion || "").slice(0, 30);
  const gamePackage = String(req.body?.gamePackage || "").slice(0, 120);
  const deviceStatus = String(req.body?.status || "connected").slice(0, 40);
  session.lastSeenAt = Date.now();
  session.deviceInfo = { appVersion, gamePackage, status: deviceStatus };
  return res.json({ success: true, serverTime: new Date(session.lastSeenAt).toISOString() });
});

app.post("/api/device/event", (req, res) => {
  cleanExpiredDeviceSessions();
  const session = findDeviceSession(req, "deviceTokenHash");
  if (!session) return res.status(401).json({ success: false, message: "Device session expired. Pair the companion again." });
  const allowedTypes = ["status", "analysis-result", "session-stopped", "command-acknowledged"];
  const type = String(req.body?.type || "status");
  const message = String(req.body?.message || "").trim().slice(0, 500);
  if (!allowedTypes.includes(type) || !message) {
    return res.status(400).json({ success: false, message: "A supported event type and a short message are required." });
  }
  const now = Date.now();
  session.lastSeenAt = now;
  session.lastEvent = {
    type,
    message,
    gamePhase: String(req.body?.gamePhase || "").slice(0, 30) || null,
    plannerStatus: String(req.body?.plannerStatus || "").slice(0, 40) || null,
    confidence: Number.isFinite(req.body?.confidence) ? Math.max(0, Math.min(1, req.body.confidence)) : null,
    at: now
  };
  return res.status(202).json({ success: true, receivedAt: new Date(now).toISOString() });
});

app.get("/api/device/command", (req, res) => {
  cleanExpiredDeviceSessions();
  const session = findDeviceSession(req, "deviceTokenHash");
  if (!session) return res.status(401).json({ success: false, message: "Device session expired. Pair the companion again." });
  const command = session.pendingCommand;
  session.pendingCommand = null;
  return res.json({ success: true, command });
});

app.post("/api/device/command", (req, res) => {
  cleanExpiredDeviceSessions();
  const session = findDeviceSession(req, "webTokenHash");
  if (!session) return res.status(401).json({ success: false, message: "Website session expired. Pair the Android companion again." });
  if (!session.deviceTokenHash || !session.lastSeenAt || Date.now() - session.lastSeenAt > DEVICE_ONLINE_WINDOW_MS) {
    return res.status(409).json({ success: false, message: "The Android companion is offline. Reopen GAMEPILOT on your phone." });
  }
  const command = String(req.body?.command || "");
  if (command !== "request_status") {
    return res.status(400).json({ success: false, message: "This command is not enabled yet." });
  }
  session.pendingCommand = { id: randomBytes(8).toString("hex"), type: command, createdAt: Date.now() };
  return res.status(202).json({ success: true, message: "Status request sent to the Android companion." });
});

app.delete("/api/device/session", (req, res) => {
  const session = findDeviceSession(req, "webTokenHash");
  if (!session) return res.status(401).json({ success: false, message: "Website session expired." });
  deviceSessions.delete(session.id);
  return res.json({ success: true, message: "Device session disconnected." });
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
