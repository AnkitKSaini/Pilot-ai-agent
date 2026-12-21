import { useState } from "react";
import ParkingLab from "./ParkingLab";
import GameAnalyzer from "./GameAnalyzer";
import DeviceConnection from "./DeviceConnection";
import { ArrowUpRight, BrainCircuit, Bot, Gamepad2, ScanEye, ShieldCheck, Sparkles, Zap, Menu, X, Play, ChevronRight, Activity, Cpu, Smartphone, Check } from "lucide-react";

const features = [
  { icon: ScanEye, title: "Screen intelligence", text: "Designed to interpret game screens, objectives, obstacles and visual states." },
  { icon: BrainCircuit, title: "Adaptive strategy", text: "Plan possible moves and refine strategies from outcomes and feedback." },
  { icon: Zap, title: "Action assistance", text: "A future-ready bridge for translating decisions into supported game actions." },
  { icon: ShieldCheck, title: "Player in control", text: "Transparent assistance with clear permissions and player-controlled sessions." },
];

export default function App() {
  const [menuOpen, setMenuOpen] = useState(false);
  const [email, setEmail] = useState("");
  const [joined, setJoined] = useState(false);
  const [error, setError] = useState("");

  function joinWaitlist(e: React.FormEvent) {
    e.preventDefault();
    if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) {
      setError("Enter a valid email address.");
      return;
    }
    const existing = JSON.parse(localStorage.getItem("gamepilot_waitlist") || "[]") as string[];
    if (!existing.includes(email)) localStorage.setItem("gamepilot_waitlist", JSON.stringify([...existing, email]));
    setJoined(true);
    setError("");
  }

  return <div className="app-shell">
    <div className="ambient ambient-one" /><div className="ambient ambient-two" />
    <header className="topbar wrap">
      <a className="brand" href="#"><span className="brand-mark"><Gamepad2 size={21}/></span><span>GAMEPILOT<span className="brand-ai"> AI</span></span></a>
      <nav className={menuOpen ? "nav nav-open" : "nav"}>
        <a href="#features" onClick={() => setMenuOpen(false)}>Capabilities</a><a href="#workflow" onClick={() => setMenuOpen(false)}>How it works</a><a href="#target" onClick={() => setMenuOpen(false)}>First game</a>
        <a className="nav-cta" href="#early-access">Get early access <ArrowUpRight size={15}/></a>
      </nav>
      <button className="mobile-menu" onClick={() => setMenuOpen(!menuOpen)} aria-label="Toggle menu">{menuOpen ? <X/> : <Menu/>}</button>
    </header>

    <main>
      <section className="hero wrap">
        <div className="hero-copy">
          <div className="eyebrow"><span className="pulse-dot"/> THE NEXT ERA OF GAMEPLAY</div>
          <h1>Play smarter.<br/><span>Go beyond</span> the game.</h1>
          <p className="hero-lead">Meet your AI gaming copilot — built to understand what’s happening on screen, think through the challenge, and help you make your next move.</p>
          <div className="hero-actions"><a className="button button-primary" href="#early-access">Explore early access <ArrowUpRight size={17}/></a><a className="text-link" href="#workflow"><Play size={15}/> See how it works</a></div>
          <div className="hero-proof"><div className="proof-avatars"><span>AI</span><span>GP</span><span>+</span></div><p><b>Built for curious players</b><br/>A new kind of gaming companion</p></div>
        </div>
        <div className="hero-visual">
          <div className="orbit orbit-a"/><div className="orbit orbit-b"/>
          <div className="visual-glow"/>
          <div className="game-card">
            <div className="game-card-top"><span><i/> GAME SESSION / PREVIEW</span><span className="live-tag">CONCEPT</span></div>
            <div className="game-scene">
              <div className="scene-grid"/><div className="scene-sun"/>
              <div className="road road-one"/><div className="road road-two"/>
              <div className="car car-one"> <span/></div><div className="car car-two"><span/></div>
              <div className="scene-label label-one"><ScanEye size={13}/> Visual scan</div>
              <div className="scene-label label-two"><Zap size={13}/> Move detected</div>
            </div>
            <div className="ai-panel"><div className="ai-avatar"><Sparkles size={18}/></div><div className="ai-panel-copy"><b>GAMEPILOT assistant</b><span>Analysing the puzzle state…</span><div className="progress"><i/></div></div><span className="thinking">THINKING</span></div>
          </div>
          <div className="float-chip chip-top"><span className="chip-icon"><BrainCircuit size={16}/></span><span><b>AI reasoning</b><small>Strategy engine</small></span></div>
          <div className="float-chip chip-bottom"><span className="chip-icon green"><Activity size={16}/></span><span><b>Player-first</b><small>You stay in control</small></span></div>
        </div>
      </section>

      <section className="metrics wrap"><div><b>01</b><span>Understand the screen</span></div><div><b>02</b><span>Reason through the puzzle</span></div><div><b>03</b><span>Recommend the next move</span></div><div className="metrics-status"><span className="pulse-dot"/> BUILDING THE FUTURE</div></section>

      <section className="section wrap" id="features">
        <div className="section-heading"><div><div className="eyebrow">YOUR ADVANTAGE, REIMAGINED</div><h2>More than an assistant.<br/><span>A smarter way to play.</span></h2></div><p>From understanding a tricky level to learning better strategies, GAMEPILOT AI is being designed around the way players actually play.</p></div>
        <div className="feature-grid">{features.map(({icon: Icon,title,text},i)=><article className="feature-card" key={title}><div className="feature-icon"><Icon size={21}/></div><span className="feature-number">0{i+1}</span><h3>{title}</h3><p>{text}</p><div className="card-line"/></article>)}</div>
      </section>

      <section className="workflow-section" id="workflow"><div className="wrap workflow-inner">
        <div className="eyebrow">A SIMPLE, INTELLIGENT LOOP</div><h2>From game screen<br/>to <span>game plan.</span></h2>
        <div className="steps"><div className="step"><div className="step-icon"><Smartphone/></div><span>STEP 01</span><h3>Capture</h3><p>Provide a supported game screen or session input.</p></div><div className="step-connector"><ChevronRight/></div><div className="step"><div className="step-icon"><Cpu/></div><span>STEP 02</span><h3>Understand</h3><p>Analyse the scene, identify objects and understand the goal.</p></div><div className="step-connector"><ChevronRight/></div><div className="step"><div className="step-icon"><Bot/></div><span>STEP 03</span><h3>Assist</h3><p>Get a reasoned suggestion for what to try next.</p></div></div>
      </div></section>

      <ParkingLab />

      <GameAnalyzer />

      <DeviceConnection />

      <section className="target-section wrap" id="target"><div className="target-copy"><div className="eyebrow">FIRST EXPERIENCE IN DEVELOPMENT</div><h2>Starting with<br/><span>Parking puzzles.</span></h2><p>Our first focused game experience is inspired by parking and traffic-jam puzzles — where every move matters. We’ll use this as a foundation to develop and validate visual understanding and move planning.</p><div className="target-points"><span><Check size={15}/> Puzzle-state recognition</span><span><Check size={15}/> Move recommendation</span><span><Check size={15}/> Feedback-driven improvement</span></div><a className="text-link" href="#early-access">Follow the journey <ArrowUpRight size={16}/></a></div><div className="target-art"><div className="parking-board"><div className="parking-head"><span>PUZZLE LAB</span><span>LEVEL / 001</span></div><div className="parking-slots"><div className="slot s1"/><div className="slot s2"/><div className="slot s3"/><div className="slot s4"/><div className="slot s5"/><div className="slot s6"/><div className="mini-car mc1"/><div className="mini-car mc2"/><div className="mini-car mc3"/><div className="mini-car mc4"/><div className="mini-car mc5"/><div className="exit-mark">EXIT ↗</div></div><div className="parking-foot"><span><i/> SIMULATION CONCEPT</span><span><Sparkles size={13}/> AI PLANNING</span></div></div></div></section>

      <section className="access-section" id="early-access"><div className="wrap access-card"><div className="access-orb"><Sparkles size={28}/></div><div className="eyebrow">BE PART OF WHAT'S NEXT</div><h2>Ready to play<br/><span>with a new perspective?</span></h2><p>Join the early-access interest list and follow the development of GAMEPILOT AI.</p>{joined ? <div className="success-message"><Check size={18}/> You're on the local demo list. Thanks for your interest!</div> : <form className="email-form" onSubmit={joinWaitlist}><input type="email" placeholder="Enter your email address" value={email} onChange={e=>setEmail(e.target.value)} aria-label="Email address"/><button className="button button-primary" type="submit">Join the list <ArrowUpRight size={16}/></button></form>}{error && <small className="form-error">{error}</small>}<small className="fine-print">Demo only: this form saves the email in this browser, it does not send it to a server.</small></div></section>
    </main>
    <footer className="footer wrap"><a className="brand" href="#"><span className="brand-mark"><Gamepad2 size={19}/></span><span>GAMEPILOT<span className="brand-ai"> AI</span></span></a><span>Think ahead. Play your way.</span><span>© 2026 GAMEPILOT AI</span></footer>
  </div>;
}