import { useRef, useState } from "react";
import { Activity, BrainCircuit, ImagePlus, LoaderCircle, ShieldCheck, Upload, X } from "lucide-react";

type AnalysisResult = {
  success: boolean;
  isGameScreen?: boolean;
  gamePhase?: string;
  level?: string | null;
  observation?: string;
  confidence?: number;
  planner?: {
    status?: string;
    reason?: string;
    totalMoves?: number;
    firstMove?: {
      vehicleId?: string;
      from?: number;
      to?: number;
      direction?: string;
    };
    exploredStates?: number;
  };
  message?: string;
};

const API_URL = (import.meta.env.VITE_API_URL || "https://gamepilot-ai-api.onrender.com").replace(/\/$/, "");
const MAX_FILE_BYTES = 2.8 * 1024 * 1024;

export default function GameAnalyzer() {
  const inputRef = useRef<HTMLInputElement>(null);
  const [file, setFile] = useState<File | null>(null);
  const [preview, setPreview] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [result, setResult] = useState<AnalysisResult | null>(null);

  function chooseFile(nextFile?: File) {
    setError("");
    setResult(null);
    if (!nextFile) return;
    if (!["image/png", "image/jpeg", "image/webp"].includes(nextFile.type)) {
      setError("Please choose a PNG, JPG, or WEBP screenshot.");
      return;
    }
    if (nextFile.size > MAX_FILE_BYTES) {
      setError("This screenshot is too large. Choose an image under 2.8 MB.");
      return;
    }
    setFile(nextFile);
    setPreview(URL.createObjectURL(nextFile));
  }

  async function analyze() {
    if (!file || busy) return;
    setBusy(true);
    setError("");
    setResult(null);
    try {
      const imageBase64 = await new Promise<string>((resolve, reject) => {
        const reader = new FileReader();
        reader.onerror = () => reject(new Error("Could not read this screenshot."));
        reader.onload = () => {
          const value = String(reader.result || "");
          const comma = value.indexOf(",");
          if (comma < 0) reject(new Error("Invalid screenshot data."));
          else resolve(value.slice(comma + 1));
        };
        reader.readAsDataURL(file);
      });

      const response = await fetch(`${API_URL}/api/game/analyze`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          imageBase64,
          mimeType: file.type,
          autonomousMode: false
        })
      });
      const data = await response.json() as AnalysisResult;
      if (!response.ok || !data.success) {
        throw new Error(data.message || "The screenshot could not be analyzed.");
      }
      setResult(data);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Could not connect to GAMEPILOT AI.");
    } finally {
      setBusy(false);
    }
  }

  function clearScreenshot() {
    if (preview) URL.revokeObjectURL(preview);
    setFile(null);
    setPreview("");
    setResult(null);
    setError("");
    if (inputRef.current) inputRef.current.value = "";
  }

  const confidence = Math.round((result?.confidence || 0) * 100);
  const firstMove = result?.planner?.firstMove;

  return (
    <section id="game-analyzer" style={{ width: "min(1120px, calc(100% - 40px))", margin: "72px auto", color: "#eef4ff" }}>
      <div style={{ display: "flex", alignItems: "center", gap: 10, color: "#70e6d0", fontSize: 11, fontWeight: 800, letterSpacing: 2 }}>
        <Activity size={16} /> LIVE SCREEN INTELLIGENCE
      </div>
      <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(min(100%, 320px), 1fr))", gap: 28, marginTop: 14 }}>
        <div>
          <h2 style={{ fontSize: "clamp(28px, 4vw, 42px)", lineHeight: 1.12, margin: "0 0 12px" }}>
            Let AI understand<br /><span style={{ color: "#70e6d0" }}>your game screen.</span>
          </h2>
          <p style={{ color: "#aab8ce", lineHeight: 1.7, maxWidth: 490 }}>
            Upload a clear Car Park 3D screenshot. GAMEPILOT will inspect the board and return a verified planning result when the puzzle is readable.
          </p>
          <div style={{ display: "flex", alignItems: "center", gap: 9, color: "#aab8ce", fontSize: 12, marginTop: 18 }}>
            <ShieldCheck size={17} color="#70e6d0" /> Analysis only — no game actions are triggered from this website.
          </div>
        </div>

        <div style={{ background: "rgba(14, 25, 45, .88)", border: "1px solid rgba(125, 158, 201, .2)", borderRadius: 20, padding: 20, minWidth: 0 }}>
          <input
            ref={inputRef}
            type="file"
            accept="image/png,image/jpeg,image/webp"
            onChange={(event) => chooseFile(event.target.files?.[0])}
            style={{ display: "none" }}
          />
          {preview ? (
            <div style={{ position: "relative" }}>
              <img src={preview} alt="Selected game screenshot" style={{ display: "block", width: "100%", maxHeight: 310, objectFit: "contain", borderRadius: 12, background: "#080e1b" }} />
              <button onClick={clearScreenshot} aria-label="Remove screenshot" style={{ position: "absolute", top: 9, right: 9, border: 0, borderRadius: 30, padding: 8, background: "#18263d", color: "white", cursor: "pointer" }}><X size={16} /></button>
            </div>
          ) : (
            <button onClick={() => inputRef.current?.click()} style={{ width: "100%", minHeight: 190, border: "1px dashed #46627e", borderRadius: 14, background: "rgba(7, 15, 29, .6)", color: "#dce8f8", display: "flex", flexDirection: "column", alignItems: "center", justifyContent: "center", gap: 10, cursor: "pointer" }}>
              <ImagePlus size={30} color="#70e6d0" />
              <b>Choose game screenshot</b>
              <span style={{ color: "#91a4bf", fontSize: 12 }}>PNG, JPG or WEBP · max 2.8 MB</span>
            </button>
          )}
          {file && <div style={{ color: "#aab8ce", fontSize: 12, margin: "12px 0" }}>{file.name}</div>}
          <button
            onClick={() => file ? void analyze() : inputRef.current?.click()}
            disabled={busy}
            style={{ width: "100%", marginTop: 14, border: 0, borderRadius: 12, padding: "14px 18px", background: busy ? "#315b65" : "linear-gradient(100deg, #61e4ce, #8bafff)", color: "#071321", fontWeight: 800, cursor: busy ? "wait" : "pointer", display: "flex", justifyContent: "center", alignItems: "center", gap: 9 }}
          >
            {busy ? <LoaderCircle size={17} /> : <><BrainCircuit size={17} /> Analyze screenshot</>}
            {busy ? "Analyzing…" : ""}
          </button>
          {error && <p role="alert" style={{ color: "#ff9eaa", fontSize: 13, lineHeight: 1.5 }}>{error}</p>}
        </div>
      </div>

      {result && (
        <div aria-live="polite" style={{ marginTop: 24, background: "rgba(14, 25, 45, .88)", border: "1px solid rgba(125, 158, 201, .2)", borderRadius: 20, padding: 22 }}>
          <div style={{ display: "flex", flexWrap: "wrap", justifyContent: "space-between", gap: 12, alignItems: "center" }}>
            <b style={{ fontSize: 17 }}>GAMEPILOT analysis</b>
            <span style={{ color: "#70e6d0", fontSize: 12, fontWeight: 700 }}>{result.gamePhase || "unknown"} · {confidence}% confidence</span>
          </div>
          <p style={{ color: "#c3d0e2", lineHeight: 1.65 }}>{result.observation || "No observation was returned."}</p>
          <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(190px, 1fr))", gap: 12 }}>
            <div style={{ background: "#0a1425", padding: 14, borderRadius: 12 }}>
              <small style={{ color: "#8fa4bf" }}>SCREEN</small>
              <div style={{ marginTop: 6, fontWeight: 700 }}>{result.isGameScreen ? "Gameplay detected" : "Gameplay not verified"}</div>
            </div>
            <div style={{ background: "#0a1425", padding: 14, borderRadius: 12 }}>
              <small style={{ color: "#8fa4bf" }}>PLANNER</small>
              <div style={{ marginTop: 6, fontWeight: 700 }}>{result.planner?.status || "Not run"}</div>
            </div>
          </div>
          {firstMove && (
            <div style={{ marginTop: 14, background: "rgba(112, 230, 208, .08)", border: "1px solid rgba(112, 230, 208, .25)", padding: 14, borderRadius: 12 }}>
              <b>Suggested first move</b>
              <p style={{ margin: "7px 0 0", color: "#c3d0e2" }}>
                Vehicle {firstMove.vehicleId || "—"} · {firstMove.direction || "move"} · {firstMove.from ?? "?"} → {firstMove.to ?? "?"}
              </p>
              {result.planner?.totalMoves != null && <small style={{ color: "#91a4bf" }}>Estimated plan: {result.planner.totalMoves} moves</small>}
            </div>
          )}
          {result.planner?.reason && <p style={{ color: "#aab8ce", fontSize: 13, lineHeight: 1.6 }}>{result.planner.reason}</p>}
        </div>
      )}
    </section>
  );
}
