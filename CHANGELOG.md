## 2026.50.0 - 2026-12-10

### Fixes
- save the emptied vote queue before paying it out (#15) (`65bff51`)
- make vote placeholders safe to resolve off the main thread (`a14115f`)
- save data.yml on a short timer and build the YAML off the main thread (`ad0a7bb`)

### Other
- Harden the vote listener (#14) (`c3ef944`)

## 2026.41.2 - 2026-10-11

### Fixes
- keep libreforge's register_vote trigger counting after a reload (`47643d1`)

## 2026.41.1 - 2026-10-11

### Fixes
- let RoyalVotes survive a PlugManX reload (`b5bc4c0`)

## 2026.41.0 - 2026-10-10

### Fixes
- use the ISO week-year for release versions (`422d91b`)

### Refactors
- read all player-facing text from config (`5f577af`)

### Documentation
- add AGENTS.md with the suite's development standards (`ba56f9e`)
- add MIT license (`a93cd13`)

### Other
- Save votes right after a payout (`b10d4d0`)

## 2026.39.0 — 2026-09-23

### ✨ Features
- report anonymous usage to bStats (`2e35aeb`)
- receive votes and pay vote rewards without a separate Votifier (`3828b5d`)

### 🐛 Fixes
- keep vote rejection messages ascii (`e2112d5`)

### 🔧 Other
- paper-api 26.2.build.121-stable -> 26.2.build.123-stable (`0e4c278`)

