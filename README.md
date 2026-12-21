# GAMEPILOT AI

An AI gaming companion platform focused on understanding game screens, planning actions, and assisting players.

## Stack
- Frontend: React + TypeScript + Vite
- Backend: Node.js + Express
- Database: MongoDB (optional until persistence features are enabled)

## Run locally
### Frontend
```bash
cd client
npm install
npm run dev
```

### Backend
```bash
cd server
npm install
npm run dev
```

The frontend runs on http://localhost:5173 and the API on http://localhost:5000.

## Current milestone
The repository starts with the responsive product website and API foundation. Live game understanding/control is a separate engineering milestone and requires a device-side Android bridge, screen capture permissions, and a game-specific action adapter. This website does not claim to control games yet.
