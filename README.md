# Cooldown

A full-stack gaming API rate limiter built using Java 21, Spring Boot 3, and vanilla HTML, CSS, and JavaScript. It protects multiplayer gaming endpoints like matchmaking, leaderboard, rewards, login, and chat from spam and bots, and lets you compare Fixed Window, Sliding Window Counter, and Token Bucket algorithms side by side.

Live Demo: https://cooldown-rate-limiter.vercel.app

## Features

- Protect 5 gaming APIs: Matchmaking, Leaderboard, Reward Claim, Login, and Chat
- Send single requests or bursts and see real HTTP 200 (allowed) and HTTP 429 (blocked) responses
- Live request feed with timestamps, window reset labels, and remaining quota or tokens
- Per-player isolation test running one spam bot against three normal players
- Real-time boundary burst test aligned to the server's clock
- Change each API's algorithm, limit, window, or token bucket settings directly from the UI
- Boundary Burst Demo comparing all three algorithms on the same 10 timestamps
- Benchmark Lab comparing the three algorithms against a Naive Log baseline
- Reset button to clear all in-memory state and start fresh

---

## Tech Stack

### Frontend
- HTML
- CSS
- JavaScript (Fetch API)

### Backend
- Java 21
- Spring Boot 3
- Maven
- JUnit 5 (tests)

### Deployment
- Vercel (Frontend)
- Railway (Backend via Docker)

---

## Project Structure

```text
cooldown-rate-limiter/
│
├── frontend/
│   ├── index.html
│   ├── styles.css
│   └── app.js
│
├── backend-java/
│   ├── Dockerfile
│   ├── pom.xml
│   └── src/
│
├── screenshots/
│   ├── playground-light.png
│   ├── boundary-burst-light.png
│   └── benchmark-lab-light.png
│
├── vercel.json
└── README.md
```

---

## Installation

### Clone Repository

```bash
git clone https://github.com/PallySaiDeekshith/cooldown-rate-limiter.git
cd cooldown-rate-limiter
```

### Backend Setup

```bash
cd backend-java
mvn spring-boot:run
```

Backend runs on `http://localhost:8080`.

### Frontend Setup

In another terminal, from the project root:

```bash
python -m http.server 5173 -d frontend
```

Open `http://localhost:5173` in your browser.

### Run Tests

```bash
mvn -f backend-java/pom.xml test
```

---

## How the Algorithms Work

### Fixed Window Counter
- Counts requests inside aligned time windows (for example 10s).
- Simple and fast, but if a user sends a burst right before the reset and another right after, up to 2x the limit can pass in a short time.

### Sliding Window Counter
- Uses the previous window's count (weighted by remaining time) plus the current window's count.
- Smooths out the reset edge so boundary bursts are blocked while still using O(1) memory per player.

### Token Bucket
- Each player has a bucket of tokens that refills steadily over time.
- Allows short bursts (good for in-game chat) while keeping the long-term average rate capped.

### Naive Log (Benchmark Baseline Only)
- Stores every request timestamp per player and scans the list on each request.
- Exact, but uses O(n) memory and time as traffic grows. Used only in the Benchmark Lab for comparison.

---

## APIs Protected

- `POST /api/game/matchmaking` — Sliding Window (5 req / 10s)
- `GET /api/game/leaderboard` — Fixed Window (10 req / 10s)
- `POST /api/game/rewards/claim` — Sliding Window (3 req / 10s)
- `POST /api/game/login` — Sliding Window (3 req / 10s)
- `POST /api/game/chat` — Token Bucket (capacity 8, 0.8 tokens/s)

---

## Screenshots

### Playground

![Playground showing live request feed with timestamps and window resets](screenshots/playground-light.png)

### Boundary Burst Demo

![Boundary Burst Demo comparing Fixed Window, Sliding Window, and Token Bucket](screenshots/boundary-burst-light.png)

### Benchmark Lab

![Benchmark Lab comparing algorithms against the Naive Log baseline](screenshots/benchmark-lab-light.png)

---

## Notes

- Rate-limit state is stored in memory inside a single backend process, so restarting the server clears it.
- Free-tier backend hosting may take up to a minute to wake up on the first request.

---

## Future Improvements

- Move in-memory state to Redis so multiple backend instances can share limits
- Add TTL eviction to automatically remove inactive player entries from memory
- Add IP-based rate limiting alongside player IDs
- Add simple Prometheus/metrics endpoint for monitoring

---

## Author

Built by Pally Sai Deekshith as a personal project to learn and demonstrate backend rate limiting algorithms with a simple, readable frontend.
