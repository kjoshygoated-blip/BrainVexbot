# VexBot Brain (Fabric 1.21.11)

A "brain" add-on for the VexBot mod. You talk in chat, Google Gemini (your AI Studio key) decides what to do,
and your bots follow, guard you, hunt mobs, fight players and build things.

## Get the jar (GitHub build)
1. Create a new GitHub repo and upload everything in this folder (keep the `.github` folder).
2. Open the **Actions** tab, wait for the `build` run to turn green.
3. Open the run, download the **vexbot-brain** artifact, unzip it, and you get `vexbot-brain-1.0.0.jar`.

## Install
Put these in the `mods` folder of your Fabric 1.21.11 server (or client for singleplayer):
`vexbot-brain-1.0.0.jar`, **Fabric API**, **VexBot**.

## First start
1. Start the server once. It creates `config/vexbot-brain.json`.
2. Get a free key at https://aistudio.google.com/apikey and put it in the config as `apiKey`
   (or run `/brain key <key>` in game, or set the `GEMINI_API_KEY` environment variable).
3. Spawn a bot with `/vexbot spawn`, then run `/brain bots`.
   If your bot is not listed under "Bots", run `/brain bot add <botName>`.
4. The first player who talks to the brain becomes the owner (or run `/brain owner <you>` from the console).

## Talking to it
Start your chat message with `bots`, `bot`, `vex`, `vexbot` or `brain`, or say a bot's name:
- `bots protect me`
- `vex kill all the zombies`
- `bots follow me` / `bots stay`
- `brain build me a small oak house`
- `bots go to 100 70 -40`
- `brain spawn a bot`
- `bots attack Steve`

`/brain listenall true` makes it hear every message (uses lots of API quota).

## Commands
`/brain key <key>` `/brain model <name>` `/brain owner <name>` `/brain bots` `/brain bot add|remove <name>`
`/brain listenall <true|false>` `/brain stop` `/brain reload` `/brain ask <message>`

## Notes
- VexBot is closed source, so the brain only uses its public `/vexbot` commands (spawn, follow, givekit...).
  Guarding, hunting and building are done by the brain itself, so the bots need to be real server-side players.
- Bots are auto-detected when their class is not the normal player class. If not, add them with `/brain bot add`.
- Building uses `fill` and `setblock`, so it needs no materials. The owner does not need to be op for builds,
  but `/vexbot` commands run as you.
- Edit `config/vexbot-brain.json` to change radius, build size, allowed `/vexbot` commands and more.
- If the GitHub build fails, send me the red error lines and I will fix them.
