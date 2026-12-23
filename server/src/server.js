import "dotenv/config";
import express from "express";
import cors from "cors";
import mongoose from "mongoose";
import { solveParkingPuzzle } from "./parkingSolver.js";
import { planWordSearch, validateWordSearchState, verifyWordSearchMove } from "./wordSearchSolver.js";
import { parseWordSearchOcr } from "./wordSearchOcr.js";
import { reconcileWordSearchTargetFrames } from "./wordSearchTargetStates.js";
import { planSlidingTraffic, validateBoardState } from "./gameDecisionEngine.js";
import { recognizeGame, listGameAdapters } from "./gameRecognition.js";

const app = express();
const port = process.env.PORT || 5000;
const allowedOrigins = (process.env.CLIENT_ORIGIN || "http://localhost:5173").split(",").map((origin) => origin.trim());
app.use(cors({ origin: allowedOrigins }));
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
    { id: "word-search-explorer", name: "Word Search Explorer", status: "verified-word-grid-planner" },
    { id: "parking-puzzle", name: "Parking & Traffic Puzzles", status: "playable-planner" }
  ]
}));

app.get("/api/game/adapters", (_req, res) => res.json({
  success: true,
  adapters: listGameAdapters()
}));

app.post("/api/game/recognize", (req, res) => {
  try {
    const body = req.body && typeof req.body === "object" ? req.body : {};
    const result = recognizeGame({
      gameTitle: body.gameTitle,
      packageName: body.packageName,
      instructionText: body.instructionText,
      visibleText: body.visibleText,
      gamePhase: body.gamePhase,
      vision: body.vision
    });
    return res.json({ success: true, recognition: result });
  } catch (error) {
    return res.status(400).json({
      success: false,
      message: error instanceof Error ? error.message : "Game recognition failed."
    });
  }
});

app.post("/api/parking/solve", (req, res) => {
  try {
    return res.json({ success: true, ...solveParkingPuzzle(req.body?.cars) });
  } catch (error) {
    return res.status(400).json({ success: false, message: error instanceof Error ? error.message : "Unable to solve this puzzle." });
  }
});

app.post("/api/game/analyze", async (req, res) => {
  // First try a fully on-device ML Kit OCR result for the supported text-target
  // Word Search game. This path does not need Gemini, a network vision provider,
  // or a cloud API key. Picture clues and uncertain OCR deliberately fall back
  // to the existing multi-frame Gemini vision pipeline below.
  let captureDiagnostics = null;
  try {
    const localPackageName = String(req.body?.packageName || "");
    const localOcrInput = req.body?.localOcr;
    const localOcr = parseWordSearchOcr(localOcrInput);
    const ocrMeta = localOcrInput?.diagnostics && typeof localOcrInput.diagnostics === "object"
      ? localOcrInput.diagnostics : {};
    captureDiagnostics = {
      packageName: localPackageName || "unknown",
      framesReceived: Array.isArray(req.body?.frames) ? Math.min(req.body.frames.length, 5) : (req.body?.imageBase64 ? 1 : 0),
      frameBytes: Array.isArray(req.body?.frames)
        ? req.body.frames.slice(0, 5).map((frame) => Math.floor(String(frame?.imageBase64 || "").length * 0.75))
        : [],
      localOcr: {
        status: String(ocrMeta.status || (localOcrInput ? "metadata-missing" : "not-run")),
        width: Number.isFinite(Number(ocrMeta.width ?? localOcrInput?.width)) ? Number(ocrMeta.width ?? localOcrInput?.width) : null,
        height: Number.isFinite(Number(ocrMeta.height ?? localOcrInput?.height)) ? Number(ocrMeta.height ?? localOcrInput?.height) : null,
        elementCount: Number.isFinite(Number(ocrMeta.elementCount)) ? Number(ocrMeta.elementCount) : (Array.isArray(localOcrInput?.lines) ? localOcrInput.lines.length : 0),
        singleLetterCount: Number.isFinite(Number(ocrMeta.singleLetterCount)) ? Number(ocrMeta.singleLetterCount) : null,
        multiCharacterCount: Number.isFinite(Number(ocrMeta.multiCharacterCount)) ? Number(ocrMeta.multiCharacterCount) : null,
        lowConfidenceCount: Number.isFinite(Number(ocrMeta.lowConfidenceCount)) ? Number(ocrMeta.lowConfidenceCount) : null,
        estimatedGridRows: Number.isFinite(Number(ocrMeta.estimatedGridRows)) ? Number(ocrMeta.estimatedGridRows) : null,
        estimatedGridColumns: Number.isFinite(Number(ocrMeta.estimatedGridColumns)) ? Number(ocrMeta.estimatedGridColumns) : null,
        rowCellCounts: Array.isArray(ocrMeta.rowCellCounts) ? ocrMeta.rowCellCounts.slice(0, 16) : [],
        scannerReason: String(ocrMeta.reason || ""),
        levelDetected: typeof ocrMeta.levelDetected === "boolean" ? ocrMeta.levelDetected : Boolean(localOcrInput?.level),
        tokenPreview: Array.isArray(ocrMeta.tokenPreview) ? ocrMeta.tokenPreview.slice(0, 24) : [],
        accepted: localOcr.accepted,
        reason: localOcr.reason || "Complete local OCR board accepted.",
        parserDiagnostics: localOcr.diagnostics || null
      }
    };
    if (localOcr.accepted) {
      const recognition = recognizeGame({
        packageName: localPackageName,
        gamePhase: "gameplay",
        vision: { mechanic: "word-search-grid" }
      });
      if (recognition.recognized && recognition.supportedForSolving && recognition.solver === "word-search") {
        const wordBoard = validateWordSearchState(localOcr.wordGridState);
        const plan = planWordSearch(wordBoard);
        const wordQueue = {
          allWords: plan.allWords || [...new Set([...wordBoard.words, ...wordBoard.foundWords])],
          completedWords: plan.completedWords || wordBoard.foundWords,
          pendingWords: plan.pendingWords || [],
          classificationCertain: true
        };
        let verification = { status: "not-required" };
        if (req.body?.expectedMove != null) {
          verification = verifyWordSearchMove(req.body.expectedMove, wordBoard);
          if (verification.status !== "passed") {
            return res.json({
              success: true,
              captureDiagnostics,
              isGameScreen: true,
              gamePhase: "gameplay",
              isAdScreen: false,
              level: localOcr.level,
              observation: localOcr.observation,
              confidence: localOcr.confidence,
              recognition,
              boardState: wordBoard,
              wordQueue,
              action: { type: "none" },
              requiresConfirmation: req.body?.autonomousMode !== true,
              verification,
              planner: {
                status: "verification-failed",
                reason: verification.reason,
                source: "on-device-ml-kit-ocr"
              }
            });
          }
        }
        const responseBase = {
          success: true,
          captureDiagnostics,
          isGameScreen: true,
          gamePhase: "gameplay",
          isAdScreen: false,
          level: localOcr.level,
          observation: localOcr.observation + " No cloud vision request was used.",
          confidence: localOcr.confidence,
          recognition,
          boardState: wordBoard,
          wordQueue,
          requiresConfirmation: req.body?.autonomousMode !== true,
          verification
        };
        if (plan.complete) return res.json({
          ...responseBase,
          action: { type: "none" },
          planner: {
            status: "all-words-found-awaiting-completion",
            remainingWords: 0,
            source: "on-device-ml-kit-ocr",
            reason: "Every text target was independently classified as completed. Waiting for the game's explicit level-complete screen."
          }
        });
        if (!plan.solved || !plan.action) return res.json({
          ...responseBase,
          action: { type: "none" },
          planner: {
            status: "no-verified-plan",
            source: "on-device-ml-kit-ocr",
            reason: plan.reason || "No unambiguous word location was found.",
            unresolvedWords: plan.unresolvedWords || 0,
            unresolvedWordList: plan.unresolvedWordList || [],
            ambiguousWords: plan.ambiguousWords || [],
            wordDiagnostics: plan.wordDiagnostics || [],
            gridDimensions: plan.gridDimensions || { rows: wordBoard.grid.length, cols: wordBoard.grid[0].length }
          }
        });
        return res.json({
          ...responseBase,
          action: plan.action,
          expectedMove: plan.expectedMove,
          planner: {
            status: "planned",
            solver: "word-search",
            source: "on-device-ml-kit-ocr",
            firstWord: plan.firstWord,
            remainingWords: plan.remainingWords,
            firstMatch: plan.firstMatch,
            wordDiagnostics: plan.wordDiagnostics || [],
            gridDimensions: plan.gridDimensions || { rows: wordBoard.grid.length, cols: wordBoard.grid[0].length }
          }
        });
      }
    }
  } catch (localOcrError) {
    console.warn("Local Word Search OCR was inconclusive; using vision fallback:", localOcrError?.message || localOcrError);
  }

  const apiKey = process.env.GEMINI_API_KEY;
  if (!apiKey) return res.status(503).json({
    success: false,
    code: "VISION_NOT_CONFIGURED",
    message: "Game vision is not configured. Add GEMINI_API_KEY to the Render service environment.",
    captureDiagnostics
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
    const configuredModel = process.env.GEMINI_MODEL || "gemini-3.8-flash";
    // Prefer currently supported vision models; skip retired Gemini 2.5 IDs even if
    // an old Render environment variable still points to one.
    const modelCandidates = [...new Set([
      configuredModel,
      "gemini-3.8-flash",
      "gemini-3.7-flash",
      "gemini-3.6-flash",
      "gemini-3.5-flash",
      "gemini-3.5-flash-lite"
    ])].filter((model) => !/^gemini-2\.5-/.test(model));
    const frameParts = frames.flatMap((frame, index) => [
      { text: "SCREEN FRAME " + (index + 1) + " of " + frames.length + " (captured sequentially; same gameplay session)." },
      { inline_data: { mime_type: frame.mimeType, data: frame.imageBase64 } }
    ]);
    const requestBody = JSON.stringify({
      contents: [{ parts: [
        { text: [
          "You are GAMEPILOT AI. Analyze these sequential screenshots from one game session as a multi-frame scan. Supported deterministic solvers are verified sliding-traffic boards and Word Search Explorer word grids.",
          "Identify the visible game title when possible, summarize the on-screen instructions verbatim or conservatively, collect readable gameplay text, and identify the actual mechanic. Return gameTitle, instructionText, visibleText, and mechanic in the JSON response. Use mechanic=word-search-grid only when an unobstructed word-search letter grid and target list are visible; use fixed-lane-sliding only for fixed-lane vehicle boards; otherwise use unsupported. Never infer a mechanic from the title alone.",
          "Use all frames together. They may reveal vehicle edges or cells obscured in one frame. Do not assume motion between frames means a vehicle changed position; only combine evidence when the board state is consistent.",
          "Inspect every frame independently and classify what is visible. Menus, reward popups, loading screens, Android Game Booster banners and companion-app screens are not active gameplay. Detect advertisements separately as gamePhase='ad' and isAdScreen=true. For an ad, identify adCloseButton only when a clearly visible close X control is present; never identify or tap the ad creative, install button, play button, learn-more button, or any other ad content. Return normalized full-screen center x,y and adCloseConfidence from 0 to 1. If the close control is absent or ambiguous, return adCloseButton=null. Select the clearest frame that shows the target game's actual unobstructed gameplay board (vehicle board for Car Park 3D, letter grid for Word Search Explorer). Use other frames only to cross-check details that are visible and consistent. Never treat an obstructed frame as proof of hidden cells. If no frame clearly shows active gameplay because overlays or other content obscure the board, set isGameScreen=false, boardState=null, and explain that no unobstructed gameplay frame was found.",
          "Identify the actual puzzle mechanic. Use mechanic='fixed-lane-sliding' only when vehicles occupy fixed grid lanes and can slide only along their own orientation. If another mechanic is used or unclear, set mechanic='unsupported'. Never force a Rush Hour interpretation.",
          "For Word Search Explorer gameplay, reconstruct every visible letter cell exactly, row by row, from the unobstructed letter grid. The grid can be rectangular, not necessarily square: support the actual visible row and column counts independently, including future 6x7, 7x8 and 8x9 levels. Never pad, crop, transpose, or force the grid into a square; every row must contain the same actual number of columns. Also return gridConfidence as a 2D numeric matrix with exactly the same row and column dimensions as grid; each value is the visual confidence from 0 to 1 for that exact letter. Do not use a generic board confidence as a substitute. If any letter cannot be read confidently, set its cell confidence below 0.82 and explain the uncertain cell; never inflate confidence or invent a letter. The target area may show text words OR picture/icon clues instead of written words. Inspect every target tile: when it is an image, identify the depicted object and convert it to its standard, simple English word that the puzzle is asking the player to find (for example, a cloud image becomes CLOUD, a moon image becomes MOON, a rainbow becomes RAINBOW, an airplane becomes AIRPLANE, a star becomes STAR, a kite becomes KITE, and a sun becomes SUN). These are examples only; identify the actual visible pictures, do not assume this fixed list. Use the exact canonical English spelling that matches the letters in the grid. If a picture could reasonably mean more than one word, do not guess: set wordGridState=null and explain which icon is ambiguous. Classify each target tile by its visible state: dark/bright or otherwise active target tiles are pending and their canonical words must be included in words; clearly faded/greyed target tiles are completed and their canonical words must be included in foundWords. Never treat a fully colored picture as completed merely because it is an image. Do not infer completion from colored lines or highlights drawn across grid letters. Return wordGridState with mechanic word-search-grid, grid as rows of single A-Z letters, gridConfidence as a matching 2D matrix of per-letter confidence values, words as the complete list of pending text targets and canonical names for pending picture targets, foundWords as the complete list of completed text targets and canonical names for completed picture targets. Geometry is mandatory for planning: inspect the OUTER EDGE of the letter-cell grid only (exclude the target-word strip, screen frame, shadows, and floating assistant). For every Word Search board return gridCorners AND boardCorners with identical topLeft, topRight, bottomRight, bottomLeft points in clockwise order; each point must be an actual visually located normalized full-screen coordinate x,y between 0 and 1. The four points describe the outer boundary of the complete letter grid, not cell centers. If you cannot locate all four corners confidently, return wordGridState=null and explain the missing geometry; never fabricate coordinates. You may alternatively return gridBounds only when the visible grid is an axis-aligned rectangle and its actual normalized left, top, right, bottom edges are clear, using {left:number,top:number,right:number,bottom:number}; do not provide bounds as a guess. Reconcile the entire visible target area on every scan; do not omit an icon or reuse stale queue state. If any target tile, icon identity, tile state, grid cell, or corner is unclear, set wordGridState=null rather than guessing. Include diagonal and backwards directions. Never invent letters or words.",
          req.body?.expectedMove?.word ? "A previous Word Search swipe is being verified for the exact target word " + String(req.body.expectedMove.word).toUpperCase().replace(/[^A-Z]/g, "") + ". Specifically inspect that exact word or its matching picture clue in the target strip across the screenshots. If and only if its target tile is now clearly faded, greyed, crossed off in the target strip, or otherwise visibly changed to the same completed state as other completed target tiles, include the exact canonical word in foundWords and do not include it in words. If it remains active or the visual state is uncertain, keep it in words and do not claim the move succeeded. Compare the latest frame with earlier frames when available. Grid-line highlights alone are never proof." : "No previous Word Search move is being verified. Classify all target tiles from their current visible state.",
          "For sliding-traffic gameplay, reconstruct the logical grid from the visible board, including isometric or perspective views. Identify the four outer corners of the playable grid, excluding frame and shadows.",
          "Return boardCorners as normalized full-screen coordinates from 0 to 1: {topLeft:{x,y},topRight:{x,y},bottomRight:{x,y},bottomLeft:{x,y}} in clockwise order.",
          "Detect width and height in logical cells. Each vehicle needs a unique short uppercase/digit id, orientation H or V along logical grid axes, zero-based row and col of first cell, and length in cells. Identify targetId and exit side left/right/top/bottom with zero-based exit index.",
          "Board state shape: {mechanic:'sliding-traffic',width:number,height:number,vehicles:[{id:string,orientation:'H'|'V',row:number,col:number,length:number}],targetId:string,exit:{side:string,index:number},boardCorners:{topLeft:{x:number,y:number},topRight:{x:number,y:number},bottomRight:{x:number,y:number},bottomLeft:{x:number,y:number}}}. boardBounds may also be included.",
          "Never guess occluded vehicles or cells. Cross-check each vehicle across all frames. If an object remains obscured or any required geometry, target, exit, or corner is uncertain, return boardState:null and state the exact ambiguity.",
          "Check that every vehicle fits inside the grid, no vehicles overlap, each occupies one straight row or column, and target aligns with exit. Do not return swipe coordinates.",
          "Return exactly one JSON object: {gameTitle:string|null,instructionText:string|null,visibleText:string[],mechanic:string|null,isGameScreen:boolean,gamePhase:string,level:string|null,observation:string,confidence:number,isAdScreen:boolean,adCloseButton:{x:number,y:number}|null,adCloseConfidence:number,boardState:object|null,wordGridState:object|null,nextLevelButton:{x:number,y:number}|null}. Always include gameTitle, instructionText, visibleText, mechanic, boardState and wordGridState. Use null for the unused board type and never omit these recognition fields. gamePhase must be one of gameplay, level-complete, level-failed, loading, ad, menu, overlay, unknown. For an advertisement set gamePhase='ad' and isAdScreen=true. Return adCloseButton only for an unmistakable close X control; do not return any coordinate on the ad itself. Set level-complete only when an unmistakable victory/level-cleared screen is visible. If a clearly labeled next-level/continue button is visible on that victory screen, return its center as normalized full-screen x,y from 0 to 1; otherwise nextLevelButton=null. Never return a button coordinate from an ad, purchase, reward, or system overlay. Set isGameScreen=true only for actual game gameplay or a verified in-game completion screen. Confidence >= 0.78 for board parsing only if all required board details are clear. If all frames are obstructed, return isGameScreen=false and boardState=null.",
          "Do not execute actions. Return only verified visual state and a deterministic plan. The Android client enforces user-authorized manual or autonomous execution. Never invent missing cells, vehicles, exits, or game rules."
        ].join(" ") },
        ...frameParts
      ] }],
      generationConfig: { temperature: 0.1, responseMimeType: "application/json" }
    });

    let response;
    let payload;
    for (let index = 0; index < modelCandidates.length; index += 1) {
      const model = modelCandidates[index];
      const endpoint = "https://generativelanguage.googleapis.com/v1beta/models/" + model +
        ":generateContent?key=" + encodeURIComponent(apiKey);
      response = await fetch(endpoint, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: requestBody
      });
      const responseText = await response.text();
      try { payload = JSON.parse(responseText); }
      catch { payload = null; }

      if (response.ok && payload) break;

      const providerMessage = payload?.error?.message || "Vision provider returned an invalid response.";
      const modelUnavailable = response.status === 404 &&
        /model .* (not found|no longer available|not available)|not supported for generatecontent/i.test(providerMessage);
      const retryable = response.status === 429 || response.status === 500 ||
        response.status === 502 || response.status === 503 || modelUnavailable ||
        /high demand|temporar|overload|resource exhausted/i.test(providerMessage);
      if (!retryable || index === modelCandidates.length - 1) {
        console.error("Gemini vision request failed:", providerMessage, "HTTP", response.status, "model", model);
        return res.status(502).json({
          success: false,
          code: "VISION_PROVIDER_UNAVAILABLE",
          message: "The vision provider is temporarily unavailable. Please try again in a moment."
        });
      }
      console.warn("Gemini model", model, "temporarily unavailable; trying fallback model.");
    }

    if (!response?.ok || !payload) {
      return res.status(502).json({
        success: false,
        code: "VISION_PROVIDER_INVALID_RESPONSE",
        message: "The vision provider returned an invalid response. Please try again."
      });
    }
    const rawText = payload?.candidates?.[0]?.content?.parts?.map((part) => part.text || "").join("").trim();
    if (!rawText) return res.status(502).json({ success: false, message: "The vision model returned no analysis." });

    let analysis;
    try { analysis = JSON.parse(rawText); }
    catch { return res.status(502).json({ success: false, message: "The vision model returned an unreadable result." }); }

    // If the main analysis parsed the letters and targets but omitted geometry,
    // make one focused vision pass over the same frames. This pass may only
    // supply visually observed coordinates; it must never invent a rectangle.
    if (analysis.wordGridState && typeof analysis.wordGridState === "object") {
      const current = analysis.wordGridState;
      const validPoint = (point) => point && Number.isFinite(point.x) && Number.isFinite(point.y) &&
        point.x >= 0 && point.x <= 1 && point.y >= 0 && point.y <= 1;
      const validCorners = (corners) => corners &&
        ["topLeft", "topRight", "bottomRight", "bottomLeft"].every((key) => validPoint(corners[key]));
      const validBounds = (bounds) => bounds &&
        [bounds.left, bounds.top, bounds.right, bounds.bottom].every((value) =>
          typeof value === "number" && Number.isFinite(value) && value >= 0 && value <= 1
        ) && bounds.right > bounds.left && bounds.bottom > bounds.top;
      if (!validCorners(current.gridCorners) && !validCorners(current.boardCorners) && !validBounds(current.gridBounds)) {
        try {
          const geometryBody = JSON.stringify({
            contents: [{ parts: [
              { text: "Look only at the Word Search Explorer letter grid in these screenshots. The grid has already been parsed as " +
                JSON.stringify(current.grid) + ". Identify the exact OUTER boundary of the letter-cell grid, excluding the target word strip, screen frame, shadows, and floating assistant. Return only one JSON object: {gridCorners:{topLeft:{x:number,y:number},topRight:{x:number,y:number},bottomRight:{x:number,y:number},bottomLeft:{x:number,y:number}},boardCorners:{topLeft:{x:number,y:number},topRight:{x:number,y:number},bottomRight:{x:number,y:number},bottomLeft:{x:number,y:number}}}. All coordinates must be normalized full-screen x,y values between 0 and 1 and must be visually measured from the screenshots. Return all four corners in clockwise order. If the grid is axis-aligned and its four outer edges are clearly visible, you may instead return {gridBounds:{left:number,top:number,right:number,bottom:number}} with normalized full-screen edges. Do not estimate, use common screen layouts, or fabricate coordinates. If any edge is unclear, return {gridCorners:null,boardCorners:null,gridBounds:null}. Do not return or change letters or target words." },
              ...frameParts
            ] }],
            generationConfig: { temperature: 0, responseMimeType: "application/json" }
          });
          const geometryModel = modelCandidates[0];
          const geometryEndpoint = "https://generativelanguage.googleapis.com/v1beta/models/" + geometryModel +
            ":generateContent?key=" + encodeURIComponent(apiKey);
          const geometryResponse = await fetch(geometryEndpoint, {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: geometryBody
          });
          if (geometryResponse.ok) {
            const geometryPayload = await geometryResponse.json();
            const geometryText = geometryPayload?.candidates?.[0]?.content?.parts?.map((part) => part.text || "").join("").trim();
            const geometry = geometryText ? JSON.parse(geometryText) : null;
            if (geometry && typeof geometry === "object") {
              if (validCorners(geometry.gridCorners)) current.gridCorners = geometry.gridCorners;
              if (validCorners(geometry.boardCorners)) current.boardCorners = geometry.boardCorners;
              if (validBounds(geometry.gridBounds)) current.gridBounds = geometry.gridBounds;
            }
          } else {
            console.warn("Focused Word Search geometry pass failed with HTTP", geometryResponse.status);
          }
        } catch (geometryError) {
          console.warn("Focused Word Search geometry pass could not produce coordinates:", geometryError?.message || geometryError);
        }
      }
    }

    // Independently re-check the target strip before planning. This focused
    // pass is intentionally separate from grid geometry recovery: a stale or
    // misread faded target must never become a fresh swipe suggestion.
    if (analysis.wordGridState && typeof analysis.wordGridState === "object") {
      const current = analysis.wordGridState;
      const cleanWords = (value) => Array.isArray(value)
        ? [...new Set(value.map((word) => String(word || "").toUpperCase().replace(/[^A-Z]/g, "")).filter(Boolean))]
        : null;
      const initialPending = cleanWords(current.words);
      const initialFound = cleanWords(current.foundWords) || [];
      if (initialPending) {
        try {
          const targetBody = JSON.stringify({
            contents: [{ parts: [
              { text: "Inspect ONLY the target-word strip/tiles in each screenshot. Do NOT infer completion from letter-grid highlights or paths. Canonical targets: " +
                JSON.stringify([...new Set([...initialPending, ...initialFound])]) +
                ". CRITICAL: classify EACH screenshot independently; never let an earlier frame override a later frame. Return frameStates as an array with one object per input screenshot, in the same order: {frame:1,states:[{word,state}]}. For EVERY frame, include EVERY canonical target exactly once. state must be active, completed, or uncertain. A dark/high-contrast tile is active; a clearly washed-out grey/faded/crossed-off tile is completed. If a tile is obscured or unclear in that particular frame, use uncertain for that word in that frame. Do not copy a state from another frame. Also return classificationCertain:boolean, words:string[], foundWords:string[] only as a summary; the server will calculate the final state by majority vote across independent frame observations. Never use grid highlights as evidence." },
              ...frameParts
            ] }],
            generationConfig: { temperature: 0, responseMimeType: "application/json" }
          });
          const targetModel = modelCandidates[0];
          const targetEndpoint = "https://generativelanguage.googleapis.com/v1beta/models/" + targetModel +
            ":generateContent?key=" + encodeURIComponent(apiKey);
          const targetResponse = await fetch(targetEndpoint, {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: targetBody
          });
          if (!targetResponse.ok) {
            throw new Error("HTTP " + targetResponse.status);
          }
          const targetPayload = await targetResponse.json();
          const targetText = targetPayload?.candidates?.[0]?.content?.parts?.map((part) => part.text || "").join("").trim();
          const targetState = targetText ? JSON.parse(targetText) : null;
          const expectedTargets = [...new Set([...initialPending, ...initialFound])].sort();
          const reconciled = reconcileWordSearchTargetFrames(expectedTargets, targetState?.frameStates, 2);
          if (reconciled.classificationCertain) {
            current.words = reconciled.words;
            current.foundWords = reconciled.foundWords;
            current.targetFrameConsensus = reconciled.diagnostics;
          } else {
            // No swipe authority when fewer than two independent frames agree
            // on every target tile. The client receives the diagnostic consensus.
            current.targetClassificationUncertain = true;
            current.targetFrameConsensus = reconciled.diagnostics;
          }
        } catch (targetError) {
          console.warn("Focused Word Search target-state pass failed:", targetError?.message || targetError);
          current.targetClassificationUncertain = true;
        }
      }
    }

    const recognition = recognizeGame({
      gameTitle: analysis.gameTitle,
      instructionText: analysis.instructionText,
      visibleText: analysis.visibleText,
      gamePhase: analysis.gamePhase,
      vision: { mechanic: analysis.mechanic }
    });

    const confidence = Number.isFinite(analysis.confidence) ? Math.max(0, Math.min(1, analysis.confidence)) : 0;
    const base = {
      success: true,
      captureDiagnostics,
      recognition,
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
      boardState: null,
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
    if (base.gamePhase === "gameplay" && recognition.recognized && recognition.supportedForSolving && recognition.solver === "word-search") {
      if (!base.isGameScreen) return res.json({ ...base, planner: { status: "waiting", reason: "No unobstructed word-search grid was detected.", framesAnalyzed: frames.length } });
      if (confidence < 0.78 || !analysis.wordGridState) return res.json({ ...base, planner: { status: "needs-clearer-scan", reason: "The letter grid or target-word list is not clear enough. No swipe will be suggested.", framesAnalyzed: frames.length } });
      if (analysis.wordGridState.targetClassificationUncertain === true) {
        // Refresh the Android queue for the currently visible level even when
        // the independent target-state check is inconclusive. Treat every
        // detected target as pending in this provisional display-only queue;
        // never mark a word complete or authorize a swipe from uncertain data.
        const provisionalPending = Array.isArray(analysis.wordGridState.words) ? analysis.wordGridState.words : [];
        const provisionalFound = Array.isArray(analysis.wordGridState.foundWords) ? analysis.wordGridState.foundWords : [];
        const provisionalAllWords = [...new Set([...provisionalPending, ...provisionalFound]
          .map((word) => String(word || "").toUpperCase().replace(/[^A-Z]/g, ""))
          .filter((word) => /^[A-Z]{2,20}$/.test(word)))];
        const provisionalWordQueue = {
          allWords: provisionalAllWords,
          completedWords: [],
          pendingWords: provisionalAllWords,
          classificationCertain: false
        };
        return res.json({
          ...base,
          wordQueue: provisionalWordQueue,
          planner: {
            status: "target-state-uncertain",
            reason: "The target strip did not reach a two-frame majority for every word. The visible target list is display-only; no word will be swiped. Frame consensus: " +
              (analysis.wordGridState.targetFrameConsensus || []).map((item) =>
                item.word + " " + item.state + " (" + item.activeVotes + " active/" + item.completedVotes + " completed)"
              ).join(", "),
            targetFrameConsensus: analysis.wordGridState.targetFrameConsensus || [],
            framesAnalyzed: frames.length
          }
        });
      }
      try {
        const rawWordGridState = analysis.wordGridState;
        const normalizeMechanic = (value) => String(value || "").toLowerCase().replace(/[^a-z]/g, "");
        const acceptedWordMechanics = new Set(["wordsearchgrid", "wordsearch", "picturewordsearch"]);
        const declaredWordMechanic = normalizeMechanic(rawWordGridState.mechanic);
        const topLevelWordMechanic = normalizeMechanic(analysis.mechanic);
        // The game recognizer has already independently selected the Word Search
        // solver above. Accept harmless naming/format variations from vision, but
        // never infer a word-search mechanic from the game title alone.
        const compatibleWordMechanic =
          acceptedWordMechanics.has(declaredWordMechanic) ||
          (!declaredWordMechanic && acceptedWordMechanics.has(topLevelWordMechanic));
        if (!compatibleWordMechanic) {
          throw new Error("Vision did not verify a compatible word-search grid mechanic. Detected: " +
            (declaredWordMechanic || topLevelWordMechanic || "missing") + ".");
        }
        // Game identity and the top-level visual mechanic are already verified
        // by the Word Search Explorer adapter. Normalize harmless model naming
        // variations only; the solver still validates every cell and corner.
        const wordBoard = validateWordSearchState({
          ...rawWordGridState,
          mechanic: "word-search-grid"
        });
        // Build the queue from this fresh, independently classified target strip
        // before checking the previous swipe. Even when a move is unverified, the
        // UI must receive the current board's queue instead of retaining stale data.
        const plan = planWordSearch(wordBoard);
        const wordQueue = {
          allWords: plan.allWords || [...new Set([...wordBoard.words, ...wordBoard.foundWords])],
          completedWords: plan.completedWords || wordBoard.foundWords,
          pendingWords: plan.pendingWords || [],
          classificationCertain: true
        };
        const expectedMove = req.body?.expectedMove;
        let verification = { status: "not-required" };
        if (expectedMove != null) {
          verification = verifyWordSearchMove(expectedMove, wordBoard);
          if (verification.status !== "passed") return res.json({
            ...base,
            boardState: wordBoard,
            verification,
            wordQueue,
            planner: { status: "verification-failed", reason: verification.reason, framesAnalyzed: frames.length }
          });
        }
        if (plan.complete) return res.json({
          ...base,
          boardState: wordBoard,
          verification,
          wordQueue,
          planner: {
            status: "all-words-found-awaiting-completion",
            remainingWords: 0,
            reason: "Every target word is verified complete. Waiting for the explicit level-complete screen.",
            framesAnalyzed: frames.length
          }
        });
        if (!plan.solved || !plan.action) return res.json({
          ...base,
          boardState: wordBoard,
          verification,
          wordQueue,
          planner: {
            status: "no-verified-plan",
            reason: plan.reason || "No unambiguous word location was found.",
            unresolvedWords: plan.unresolvedWords || 0,
            unresolvedWordList: plan.unresolvedWordList || [],
            ambiguousWords: plan.ambiguousWords || [],
            wordDiagnostics: plan.wordDiagnostics || [],
            gridDimensions: plan.gridDimensions || { rows: wordBoard.grid.length, cols: wordBoard.grid[0].length },
            framesAnalyzed: frames.length
          }
        });
        return res.json({
          ...base,
          boardState: wordBoard,
          verification,
          wordQueue,
          action: plan.action,
          expectedMove: plan.expectedMove,
          planner: {
            status: "planned",
            solver: "word-search",
            firstWord: plan.firstWord,
            remainingWords: plan.remainingWords,
            firstMatch: plan.firstMatch,
            wordDiagnostics: plan.wordDiagnostics || [],
            gridDimensions: plan.gridDimensions || { rows: wordBoard.grid.length, cols: wordBoard.grid[0].length },
            framesAnalyzed: frames.length
          }
        });
      } catch (error) {
        return res.json({ ...base, planner: { status: "board-rejected", reason: error instanceof Error ? error.message : "Word-search grid validation failed.", framesAnalyzed: frames.length } });
      }
    }

    if (base.gamePhase === "gameplay" &&
        (!recognition.recognized || !recognition.supportedForSolving || recognition.solver !== "sliding-traffic")) {
      return res.json({
        ...base,
        planner: {
          status: "unsupported-game",
          reason: recognition.reason || "No compatible, verified solver is available for this game. No gameplay action will be suggested.",
          framesAnalyzed: frames.length
        }
      });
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

        const expectedVehicleId = typeof expectedMove.vehicleId === "string"
          ? expectedMove.vehicleId
          : null;
        const observedMove = validatedBoard.vehicles.some((vehicle) =>
          (!expectedVehicleId || vehicle.id === expectedVehicleId) &&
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
        vehicleId: movedVehicle.id,
        orientation: movedVehicle.orientation,
        row: movedVehicle.orientation === "H" ? movedVehicle.row : plan.firstMove.to,
        col: movedVehicle.orientation === "H" ? plan.firstMove.to : movedVehicle.col,
        length: movedVehicle.length
      };

      return res.json({
        ...base,
        boardState: validatedBoard,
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
