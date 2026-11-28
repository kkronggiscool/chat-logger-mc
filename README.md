# Chat Logger (Fabric, client-side)

Commands:
- `/chatlog start`  – start logging the current server (continues an existing file if there is one)
- `/chatlog stop`   – stop and save
- `/chatlog status`

Files: `%USERPROFILE%\Documents\<server-ip>.jsonl` (e.g. `donutsmp.net.jsonl`), JSON Lines: one object per line:
`{ "username", "message", "timestamp" (ISO-8601 UTC), "type" ("CHAT" | "SYSTEM") }`.

Logging also saves every 30s, and stops+saves on disconnect / game close.

Build: push to GitHub; the jar appears under Actions -> Build -> Artifacts. Locally: `gradle build`
(jar in `build/libs/`, not the `-sources` one).
