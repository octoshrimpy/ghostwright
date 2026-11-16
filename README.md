# Ghostwright

Client-only fake creative for Fabric. Toggle ghost mode and build freely: every placement and break goes into a local
ghost layer instead of the world, and nothing is sent to the server. Ghost blocks can stay visible after you leave ghost
mode, so you can use them as a guide while building for real.

## Features

- **Ghost mode** (`G`): place and break blocks and entities in a local layer. Gameplay packets are blocked while it's on.
- **Slots**: keep separate ghost layers and switch between them.
- **Show outside ghost mode**: keep ghost blocks drawn over the real world as a build guide (unbound by default).
- **Operations menu** (`N` while ghosting): undo/redo, history, discard nearby changes, move changes between slots.
- **Materials list** (hold `M`): the blocks your ghost build needs.
- **Quick settings** (hold `Left Alt`).
- **Axiom**: Axiom tools edit the ghost layer while ghost mode is on, with Axiom's undo history kept separate. Axiom
  placements can be converted into ghost blocks.
- **Buildprint**: ghost edits can be written into Buildprint blueprints.
- **Co-op**: link with other players running Ghostwright on the same server and see each other's ghost edits live.

All keys can be rebound in Options > Controls > Key Binds. Settings are under Mod Menu, or in `config/ghostwright/`.

## Requirements

- Minecraft 26.3, Fabric Loader 0.19.5+, Java 25
- [Fabric API](https://modrinth.com/mod/fabric-api)
- [YetAnotherConfigLib](https://modrinth.com/mod/yacl)
- Optional: [Axiom](https://modrinth.com/mod/axiom), [Buildprint](https://modrinth.com/mod/buildprint),
  [Mod Menu](https://modrinth.com/mod/modmenu)

## Co-op and privacy

Co-op connects players directly over UDP, without a relay server. To set up a link, Ghostwright:

1. Exchanges keys with the invited player over private chat messages (`/msg` by default). Only public keys and
   encrypted data go through chat.
2. Asks a public STUN server (`stun.l.google.com`, falling back to `stun.cloudflare.com`) for your public IP and port.
   That server sees your IP address.
3. Sends your encrypted address only to the player you invited or accepted. **That player learns your public IP
   address.**

Only link with people you'd share your IP address with. Nothing co-op related happens until you send or accept an invite.

## Building

```sh
./gradlew build check
```

The jar is written to `build/libs/`. `check` runs the smoke tests. Gradle downloads every dependency, including
compile-only copies of Axiom and Buildprint from Modrinth's Maven. Those two are never bundled into the jar.

## License

[MIT](LICENSE)
