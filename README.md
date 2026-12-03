# Ghostwright

Client-only fake creative for Fabric. Build in a ghost layer only you can see, then use it as a guide to build for real.

<!-- TODO: main screenshot or GIF -->

- [For players](#for-players)
- [For developers](#for-developers)

## For players

### Requirements

- Minecraft 26.3, Java 25
- [Fabric Loader](https://fabricmc.net/use/installer/) 0.19.5 or newer
- [Fabric API](https://modrinth.com/mod/fabric-api)
- [YetAnotherConfigLib](https://modrinth.com/mod/yacl)
- Optional: [Axiom](https://modrinth.com/mod/axiom), [Buildprint](https://modrinth.com/mod/buildprint),
  [Mod Menu](https://modrinth.com/mod/modmenu)

### Install

1. Install Fabric Loader.
2. Download Ghostwright from [Releases](https://github.com/octoshrimpy/ghostwright/releases).
3. Put Ghostwright, Fabric API and YetAnotherConfigLib in `mods/`.

Some servers may not allow mods like this. Check the rules first.

### Guide

#### Keys

| Key | Action |
|---|---|
| `G` | Toggle ghost mode |
| `N` | Open the operations menu (ghost mode only) |
| Hold `M` | Show the materials list |
| Hold `Left Alt` | Trees in ghost mode, quick settings outside it |
| Unbound | Show or hide ghost blocks outside ghost mode |

Change keys in Options > Controls > Key Binds. Change settings in Mod Menu or `config/ghostwright/`.

Hold `Left Alt` and click a `[-]` or `[+]` header to collapse or expand the trees and materials menus. Keep `M` held for
materials.

#### Design your build

Press `G` and build as you would in creative. Press `G` again to return to where you started, with your real inventory.

Gameplay packets are blocked in ghost mode. Your real body stays where you left it and can still be hurt. By default,
ghost mode ends if you take damage, die, change dimension or game mode, or get teleported by the server.

#### Build it for real

Ghost blocks are hidden outside ghost mode by default. Turn on **Show ghost blocks in the real world** in settings, or
bind its key. Then:

- Hold `M` to see what you need and what you have.
- Hold `Left Alt` for quick settings: opacity, slots and one layer at a time.
- Turn on **Easy place** to copy each ghost block's orientation.
- Turn on **Easy break** to protect every block the ghost doesn't remove or replace.

#### Edit your build

Press `N` in ghost mode to:

- undo, redo and browse history
- discard nearby changes
- switch between 9 slots, or move changes to another one

#### Trees and mushrooms

Hold `Left Alt` in ghost mode and pick one. Scroll or use the arrows to see more. A turning preview shows the next tree,
and updates as you reroll, randomize or change settings. The tree may differ where blocks are in the way.

You get a glowing sapling, mushroom or fungus. Right-click with it to grow the tree. Switch to other items to build as
usual, then switch back to place another. Pick the tree again in the menu to stop.

#### Share with a book

**Export:** outside ghost mode, hold a book and quill and run `/ghostwright export [slot]`. This overwrites the book.

**Import:** hold the book and run `/ghostwright import [slot]`. Or turn on ghost block viewing, hold `Left Ctrl`, open
the book and click the import button.

Both use the active slot if you don't pick one. Blocks keep their exact coordinates. Import in the same dimension.

To export part of a build, hold a book and quill in ghost mode. Left-click and right-click set two corners, and
middle-click grows the box. Press `N`, click **Select box**, then **Write to book**. You need a real book and quill in your
hotbar. This sends the book to the server.

#### Co-op

Build with other Ghostwright players on the same server:

1. Open Co-op in the `N` menu and click a player, or run `/ghostwright invite <player>`.
2. They accept from chat.
3. Run `/ghostwright leave` to stop.

Can't connect? Run `/ghostwright nat` to check your network. You can't switch slots while linked.

Co-op connects players directly over UDP:

- **Players you link with can see your public IP address.** Only link with people you trust with it.
- Chat carries only public keys and encrypted data, sent with `/msg` by default. Server staff may see these messages.
- A public STUN server finds your address, so it sees your IP too. Ghostwright uses `stun.l.google.com`, then
  `stun.cloudflare.com`.

No co-op connection starts until you send or accept an invite, or run the network check.

#### Axiom and Buildprint

- **Axiom:** its tools edit the ghost layer in ghost mode, with separate undo history. The `N` menu can turn an Axiom
  placement into ghost blocks.
- **Buildprint:** ghost edits can be saved to a blueprint.

## For developers

### Build and run

```sh
./gradlew build       # compile, test and write the jar to build/libs/
./gradlew runClient   # start Minecraft with the mod
./gradlew checkLink   # run one smoke test; build.gradle lists them all
```

Gradle needs Java 21 or newer to start. It downloads Java 25 if needed.

Axiom and Buildprint are compile-only and never bundled. To test with them or Mod Menu, put their jars in `run/mods/`.

### Code layout

Code lives in `src/main/java/dev/ghostwright/`:

| Path | Contents |
|---|---|
| Top level | Ghost mode, layers, saving, undo and placement |
| `axiom/` | Axiom integration |
| `config/` | Settings and settings screen |
| `coop/` | Player-to-player links |
| `mixin/` | Hooks into Minecraft and Axiom |
| `render/` | Ghost block drawing |
| `ui/` | Menus and on-screen panels |

Smoke tests live in `src/smoke/`. Each is a plain `main` method that throws on failure.

## License

[MIT](LICENSE)
