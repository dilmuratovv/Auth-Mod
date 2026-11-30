# AuthMod (NeoForge 1.21.1)

A **100% server-side** authentication mod for offline/cracked Minecraft `1.21.1` (NeoForge) servers. Uses **no custom network payloads**, so players do **not** need to install any mod on their client.

## Features
- **PBKDF2WithHmacSHA256 Hashing:** 65,536 iterations with a unique random 16-byte salt per account.
- **Full Pre-Auth Isolation:** Unauthenticated players are held at world spawn in Spectator mode with their inventory hidden and all movement, chat, commands, block edits, item drops, and damage blocked.
- **Brute-Force & Duplicate Protection:**
  - `60s` login timeout.
  - `5` max failed attempts → `5m` temporary lockout.
  - Blocks duplicate logins with the same username (case-insensitive).
- **DeathBan Integration:** Automatically triggers vanilla respawn upon login if the player died while banned.

## Installation
1. Place `authmod-1.0.0.jar` into the server's `/mods` directory.
2. Recommended in `server.properties`: `enforce-secure-profile=false` for offline-mode clients.
3. Account data is stored in `/config/authmod/accounts.json`.

## Commands
### Player Commands
| Command | Description |
|---|---|
| `/register <password> <confirm>` | Creates a new account (6–32 characters). |
| `/login <password>` | Authenticates and restores inventory & position. |
| `/changepassword <old> <new> <confirm>` | Changes your account password. |

### Admin Commands (OP / Level 2+)
| Command | Description |
|---|---|
| `/auth unregister <player>` | Removes a player's account and disconnects them if online. |
| `/auth resetpassword <player> <new>` | Resets a player's password. |
| `/auth info <player>` | Shows online status, last IP, and last login time. |

## Building
```bash
gradle build
```
Output JAR: `build/libs/authmod-1.0.0.jar`
