import { useCallback, useEffect, useState } from "react";
import { Activity, CheckCircle2, Circle, Link2, LoaderCircle, RefreshCw, Smartphone, Unplug } from "lucide-react";

const API_URL = (import.meta.env.VITE_API_URL || "https://gamepilot-ai-api.onrender.com").replace(/\/$/, "");
const STORAGE_KEY = "gamepilot_device_web_token";
const STORAGE_CODE_KEY = "gamepilot_device_pairing_code";

type DeviceSession = {
  id: string;
  status: "online" | "offline" | "waiting-for-device";
  paired: boolean;
  lastSeenAt: string | null;
  deviceInfo: { appVersion?: string; gamePackage?: string; status?: string } | null;
  lastEvent: { type: string; message: string; at: string } | null;
  expiresAt: string;
};

export default function DeviceConnection() {
  const [token, setToken] = useState(() => window.sessionStorage.getItem(STORAGE_KEY) || "");
  const [pairingCode, setPairingCode] = useState(() => window.sessionStorage.getItem(STORAGE_CODE_KEY) || "");
  const [session, setSession] = useState<DeviceSession | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  const refreshStatus = useCallback(async () => {
    if (!token) return;
    try {
      const response = await fetch(`${API_URL}/api/device/session`, {
        headers: { Authorization: `Bearer ${token}` }
      });
      const data = await response.json();
      if (!response.ok || !data.success) {
        if (response.status === 401) {
          window.sessionStorage.removeItem(STORAGE_KEY);
          setToken("");
          setSession(null);
        }
        throw new Error(data.message || "Could not read device status.");
      }
      const currentSession = data.session as DeviceSession;
      setSession(currentSession);
      if (currentSession.paired) {
        window.sessionStorage.removeItem(STORAGE_CODE_KEY);
        setPairingCode("");
      }
      setError("");
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Connection check failed.");
    }
  }, [token]);

  useEffect(() => {
    if (!token) return;
    void refreshStatus();
    const interval = window.setInterval(() => void refreshStatus(), 5000);
    return () => window.clearInterval(interval);
  }, [token, refreshStatus]);

  async function createPairing() {
    setBusy(true);
    setError("");
    setNotice("");
    setPairingCode("");
    try {
      const response = await fetch(`${API_URL}/api/device/pairing`, { method: "POST" });
      const data = await response.json();
      if (!response.ok || !data.success) throw new Error(data.message || "Could not create a pairing code.");
      window.sessionStorage.setItem(STORAGE_KEY, data.webToken);
      window.sessionStorage.setItem(STORAGE_CODE_KEY, data.pairingCode);
      setToken(data.webToken);
      setPairingCode(data.pairingCode);
      setSession(null);
      setNotice("Enter this six-digit code in the GAMEPILOT Android app. It expires in five minutes.");
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Could not connect to GAMEPILOT API.");
    } finally {
      setBusy(false);
    }
  }

  async function requestStatus() {
    if (!token) return;
    setBusy(true);
    setError("");
    setNotice("");
    try {
      const response = await fetch(`${API_URL}/api/device/command`, {
        method: "POST",
        headers: { "Content-Type": "application/json", Authorization: `Bearer ${token}` },
        body: JSON.stringify({ command: "request_status" })
      });
      const data = await response.json();
      if (!response.ok || !data.success) throw new Error(data.message || "Could not send a request.");
      setNotice(data.message || "Request sent.");
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Command request failed.");
    } finally {
      setBusy(false);
    }
  }

  async function disconnect() {
    if (token) {
      try {
        await fetch(`${API_URL}/api/device/session`, {
          method: "DELETE",
          headers: { Authorization: `Bearer ${token}` }
        });
      } catch { /* Local credentials are still cleared if the network is unavailable. */ }
    }
    window.sessionStorage.removeItem(STORAGE_KEY);
    window.sessionStorage.removeItem(STORAGE_CODE_KEY);
    setToken("");
    setSession(null);
    setPairingCode("");
    setNotice("Website session disconnected.");
    setError("");
  }

  const online = session?.status === "online";

  return (
    <section id="device-connection" style={{ width: "min(1120px, calc(100% - 40px))", margin: "72px auto", color: "#eef4ff" }}>
      <div style={{ display: "flex", alignItems: "center", gap: 10, color: "#70e6d0", fontSize: 11, fontWeight: 800, letterSpacing: 2 }}>
        <Link2 size={16} /> ANDROID COMPANION LINK
      </div>
      <div style={{ marginTop: 14, padding: 24, borderRadius: 20, border: "1px solid rgba(125, 158, 201, .2)", background: "rgba(14, 25, 45, .88)" }}>
        <div style={{ display: "flex", justifyContent: "space-between", alignItems: "flex-start", gap: 16, flexWrap: "wrap" }}>
          <div style={{ maxWidth: 620 }}>
            <h2 style={{ fontSize: "clamp(26px, 4vw, 38px)", lineHeight: 1.15, margin: "0 0 10px" }}>
              Connect your <span style={{ color: "#70e6d0" }}>Android device.</span>
            </h2>
            <p style={{ color: "#aab8ce", lineHeight: 1.7, margin: 0 }}>
              Pair the GAMEPILOT companion with this website using a short-lived code. The connection status refreshes automatically.
            </p>
          </div>
          <div style={{ display: "inline-flex", alignItems: "center", gap: 8, borderRadius: 30, padding: "9px 13px", background: "rgba(4, 12, 24, .7)", color: online ? "#70e6d0" : "#aab8ce", fontSize: 12, fontWeight: 700 }}>
            {online ? <CheckCircle2 size={16} /> : <Circle size={12} />}
            {session?.status === "online" ? "DEVICE ONLINE" : session?.status === "offline" ? "DEVICE OFFLINE" : session?.status === "waiting-for-device" ? "WAITING FOR DEVICE" : "NOT CONNECTED"}
          </div>
        </div>

        {!token ? (
          <button onClick={() => void createPairing()} disabled={busy} style={{ marginTop: 22, border: 0, borderRadius: 12, padding: "13px 18px", background: "linear-gradient(100deg, #61e4ce, #8bafff)", color: "#071321", fontWeight: 800, cursor: busy ? "wait" : "pointer", display: "inline-flex", alignItems: "center", gap: 9 }}>
            {busy ? <LoaderCircle size={17} /> : <Smartphone size={17} />}
            {busy ? "Creating code…" : "Connect Android companion"}
          </button>
        ) : (
          <div style={{ marginTop: 22, display: "flex", gap: 18, alignItems: "center", flexWrap: "wrap" }}>
            {pairingCode && !session?.paired && (
              <div style={{ padding: "14px 18px", borderRadius: 14, background: "#081323", border: "1px solid rgba(112, 230, 208, .25)" }}>
                <div style={{ color: "#91a4bf", fontSize: 10, letterSpacing: 1.5, fontWeight: 800 }}>PAIRING CODE</div>
                <div style={{ color: "#70e6d0", fontSize: 32, fontWeight: 900, letterSpacing: 7, marginTop: 5 }}>{pairingCode}</div>
                <div style={{ color: "#91a4bf", fontSize: 11, marginTop: 5 }}>Expires in 5 minutes</div>
              </div>
            )}
            {session?.paired && (
              <div style={{ color: "#c6d4e8", fontSize: 13, lineHeight: 1.7 }}>
                <div><b>Session:</b> {session.id.slice(0, 12)}…</div>
                <div><b>App:</b> {session.deviceInfo?.appVersion || "Connected"}</div>
                <div><b>Game:</b> {session.deviceInfo?.gamePackage || "Not reported"}</div>
                <div><b>Last heartbeat:</b> {session.lastSeenAt ? new Date(session.lastSeenAt).toLocaleTimeString() : "Waiting…"}</div>
              </div>
            )}
            <div style={{ display: "flex", gap: 9, flexWrap: "wrap" }}>
              <button onClick={() => void refreshStatus()} disabled={busy} style={{ border: "1px solid #46627e", borderRadius: 10, padding: "11px 14px", background: "transparent", color: "#dce8f8", cursor: "pointer", display: "inline-flex", alignItems: "center", gap: 8 }}>
                <RefreshCw size={15} /> Refresh
              </button>
              <button onClick={() => void requestStatus()} disabled={busy || !online} style={{ border: "1px solid rgba(112,230,208,.4)", borderRadius: 10, padding: "11px 14px", background: "rgba(112,230,208,.08)", color: "#70e6d0", cursor: online ? "pointer" : "not-allowed", display: "inline-flex", alignItems: "center", gap: 8 }}>
                <Activity size={15} /> Request status
              </button>
              <button onClick={() => void disconnect()} style={{ border: "1px solid rgba(255,158,170,.35)", borderRadius: 10, padding: "11px 14px", background: "transparent", color: "#ff9eaa", cursor: "pointer", display: "inline-flex", alignItems: "center", gap: 8 }}>
                <Unplug size={15} /> Disconnect
              </button>
            </div>
          </div>
        )}
        {session?.lastEvent && <p style={{ color: "#aab8ce", fontSize: 12, margin: "16px 0 0" }}>{session.lastEvent.message}</p>}
        {notice && <p role="status" style={{ color: "#70e6d0", fontSize: 12, margin: "14px 0 0" }}>{notice}</p>}
        {error && <p role="alert" style={{ color: "#ff9eaa", fontSize: 12, margin: "14px 0 0" }}>{error}</p>}
        <p style={{ color: "#8295b0", fontSize: 11, lineHeight: 1.6, margin: "18px 0 0" }}>
          Pairing only establishes a secure connection. Screen capture and gameplay controls still require explicit approval on your phone.
        </p>
      </div>
    </section>
  );
}
