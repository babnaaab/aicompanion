<p align="center"><img src=".github/icon.png" width="160" alt="Bonky"></p>

# AI Companion

A tiny AI puppy for Minecraft (Fabric, Java Edition 26.3) that follows you around, talks with you by voice and helps you play.
His name is **Bonky**, and he's a baby version of the YouTuber sadbonker.

- **Talk to him** by holding the push-to-talk key, or type `@ai <message>` in chat.
- **He talks back** out loud, reacts to what's happening, remembers things about your world and can go places (check out animals, scout ahead, sit, wait...).
- **Pick him up** with `G` and carry him in your off hand, like a totem.
- **Donut SMP aware:** on donutsmp.net he knows how the server's economy works.
- **Flashback support:** he's recorded into your replays, and you can make him look at the camera with `K`.

## Download

**[Download ai-companion-1.0.1.jar](https://github.com/babnaaab/aicompanion/raw/main/download/ai-companion-1.0.1.jar)** (Minecraft Java 26.3, Fabric)

## What you need

- Minecraft Java 26.3 with [Fabric Loader](https://fabricmc.net/) and [Fabric API](https://modrinth.com/mod/fabric-api)
- A free [Groq](https://console.groq.com/keys) API key

## Setup

1. [Download the mod](https://github.com/babnaaab/aicompanion/raw/main/download/ai-companion-1.0.1.jar) and put it in your `mods` folder, together with [Fabric API](https://modrinth.com/mod/fabric-api).
2. Get a free key: sign in at [console.groq.com/keys](https://console.groq.com/keys) and click **Create API Key**.
3. Join a world and type `@ai key` followed by your key, e.g. `@ai key gsk_abc123...`. Paste the whole key **without** `<` `>` around it. He tests it right away.
4. Hold your push-to-talk key (the side mouse button by default) and say hi.

> **Never show your key on stream or in a video.** If it leaks, delete it on the Groq page and make a new one.

## Keys

Change these in **Options > Controls > AI Companion**.

| Key | Default | What it does |
|---|---|---|
| Push to talk | Side mouse button (Mouse 4) | Hold it and talk, let go and he answers |
| Pick up | `G` | Pick him up into your off hand, press again to put him down |
| Look at camera | `K` | In a Flashback replay: press when he should look at the camera, and again when he should stop |

## Commands

Everything is typed in chat and starts with `@ai`. Anything that isn't a command is sent to him as a message, so `@ai what should I do today?` just talks to him.

### Getting started

| Command | What it does |
|---|---|
| `@ai <message>` | Talk to him by typing |
| `@ai help` | Shows all commands in game |
| `@ai key gsk_...` | Saves your Groq key and tests it (paste the key itself, no `< >`) |
| `@ai groq test` | Checks that your key works |
| `@ai status` | Shows your settings, voice, mic, push-to-talk key and the last error, if any |

### His voice and your mic

| Command | What it does |
|---|---|
| `@ai voice on` / `off` | Turns his voice on or off (with it off, he only types) |
| `@ai voice <name>` | Picks a different voice: `autumn`, `diana`, `hannah`, `austin`, `daniel` or `troy` (default `troy`) |
| `@ai pitch <number>` | Makes his voice higher or lower, from `0.5` to `2.0` (default `1.65`) |
| `@ai mic on` / `off` | Turns push-to-talk on or off |

### His personality

| Command | What it does |
|---|---|
| `@ai name <name>` | Renames him |
| `@ai personality <description>` | Gives him a new personality, e.g. `@ai personality grumpy but secretly loves the player` |
| `@ai proactive on` / `off` | Whether he comments on things by himself (you dying, a boss showing up, long quiet stretches...) or only answers you |
| `@ai donut on` / `off` / `auto` | Donut SMP knowledge. `auto` (default) turns it on only when you're on donutsmp.net |

### Memory

He remembers things about each world or server on his own (your base, things you told him, what happened). You can also manage it yourself:

| Command | What it does |
|---|---|
| `@ai remember <fact>` | Tells him something to always remember, e.g. `@ai remember my base is the big oak house` |
| `@ai forget <text>` | Removes a memory that contains that text |
| `@ai place <name>` | Saves where you're standing as a named place, so he knows where "home" or "the farm" is |
| `@ai memory` | Shows how much he remembers and his summary of your world |
| `@ai reset` | Makes him forget the current conversation (long-term memory is kept) |
| `@ai wipe memory` | Deletes everything he remembers about this world (asks you to confirm with `@ai wipe memory confirm`) |

### Recording

| Command | What it does |
|---|---|
| `@ai immersive on` / `off` | Hides his chat lines and status box, so he only talks out loud. Good for recording |
| `@ai cues` | In a Flashback replay: lists the look-at-camera moments you set with `K` |
| `@ai cues clear` | Removes all look-at-camera moments in that replay |

### Other

| Command | What it does |
|---|---|
| `@ai reload` | Reloads the config file after you edited it by hand |
| `@ai groq model <id>` | Uses a different Groq chat model (for advanced users) |

## Talking to him

Just talk normally. He can:

- **Follow you, stay, or hide behind you:** "stay here", "come with me", "hide!"
- **Go places:** "go check out those cows", "scout ahead", "explore a bit"
- **Sit and dance:** "sit", "dance for me"
- **Help with the game:** ask him about crafting, mobs, farms, or making money on Donut SMP. He sees what you're holding, your inventory, your health and what's around you.

He can't mine, build, fight, carry items or open chests. He's a tiny puppy.

## Privacy

- Everything runs on **your own** Groq key: his brain, his voice and hearing you. Your key is stored only in `.minecraft/config/aicompanion-pup.json`.
- The mod is client-side only. It never sends anything to the Minecraft server, and other players can't see him.

## Free Groq limits

On Groq's free tier, his voice is limited to about 100 lines a day (after that he types), and replies to about 2 a minute.
Hearing you has plenty of room.

## Troubleshooting

**"the Groq API key is wrong or expired"**
- Copy the key again from [console.groq.com/keys](https://console.groq.com/keys). It starts with `gsk_` and is only shown once when you create it; if you lost it, make a new one.
- Paste the whole key, with nothing around it: `@ai key gsk_...`.
- Check that you didn't delete the key on the Groq page.

**He stopped talking out loud**
Groq's free voice limit is about 100 lines a day. He keeps typing until it resets.

## Building

```
./gradlew build
```
Needs Java 25. The jar ends up in `build/libs/`.

## License

[MIT](LICENSE)
