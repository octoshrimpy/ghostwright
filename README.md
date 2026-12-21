# Ghostwright

Creative mode that only exists on your screen. Plan a build with ghost blocks nobody else can see, then follow them to
build it for real. It's a Fabric mod, and it's client-only, so the server doesn't need it.

![A half-built cottage with ghost blocks showing what is left to build](docs/images/build-guide.png)

- [For players](#for-players)
- [For developers](#for-developers)

## For players

### Requirements

- Minecraft 26.3 and Java 25
- [Fabric Loader](https://fabricmc.net/use/installer/) 0.19.5 or newer
- [Fabric API](https://modrinth.com/mod/fabric-api)
- [YetAnotherConfigLib](https://modrinth.com/mod/yacl)
- Optional: [Axiom](https://modrinth.com/mod/axiom) 6.2.0 or newer, [Buildprint](https://modrinth.com/mod/buildprint),
  [Mod Menu](https://modrinth.com/mod/modmenu)

### Install

1. Install Fabric Loader.
2. Grab Ghostwright from [Releases](https://github.com/octoshrimpy/ghostwright/releases).
3. Drop Ghostwright, Fabric API and YetAnotherConfigLib into your `mods/` folder.

Some servers don't allow mods like this, so check the rules before you bring it along.

### Guide

#### Keys

| Key | What it does |
|---|---|
| `G` | Turns ghost mode on or off |
| `N` | Opens the operations menu (ghost mode only) |
| Hold `M` | Shows the materials list |
| Hold `Left Alt` | Trees in ghost mode, quick settings outside it |
| Not set | Shows or hides ghost blocks outside ghost mode |

You can change any of these in Options > Controls > Key Binds. Other settings are in Mod Menu, or in `config/ghostwright/`
if you'd rather edit files.

Menus in the way? Hold `Left Alt` and click the `[-]` or `[+]` on the trees or materials menu to fold it up or open it
again. For materials, keep holding `M` too.

#### Design your build

![Building a cottage in ghost mode](docs/images/ghost-mode.png)

Press `G` and build like you're in creative. When you're done, press `G` again and you're back where you started, with
your real inventory.

While you're in ghost mode, your gameplay packets don't go to the server. Your real body stays where you left it, and
**it can still get hurt**, so park it somewhere safe. By default, you'll get pulled out of ghost mode if you take damage,
die, change dimension or game mode, or the server teleports you.

#### Build it for real

![The materials list, with items you have in green](docs/images/materials.png)

![Quick settings above the hotbar](docs/images/quick-settings.png)

Ghost blocks start out hidden when you leave ghost mode. To see them, turn on **Show ghost blocks in the real world** in
settings, or set a key for it. Then:

- Hold `M` to see what you need and what you've already got.
- Hold `Left Alt` to change opacity, switch slots or show one layer at a time.
- Turn on **Easy place** and your blocks will face the same way as the ghost ones.
- Turn on **Easy break** so you can only break blocks the ghost removes or replaces.

#### Edit your build

![The operations menu](docs/images/operations.png)

Press `N` in ghost mode to:

- undo, redo or look through your history
- throw out nearby changes
- switch between 9 slots, or move changes from one to another

#### Trees and mushrooms

![The tree menu with a preview of the next tree](docs/images/trees.png)

Hold `Left Alt` in ghost mode and pick one. Scroll or use the arrows to see more. You'll get a spinning preview of the
next tree, and it updates when you reroll, randomize or change settings. The real result can look a bit different if
there are blocks in the way.

After the vanilla trees come the procedural-trees lab species. They have no settings: reroll or randomize picks
another of 16 shapes.

Once you pick, you get a glowing sapling, mushroom or fungus. Right-click with it to grow your tree. You can switch to
other items to keep building, then switch back when you want another tree. To stop, pick the same tree in the menu again.

#### Share with a book

**Export:** outside ghost mode, hold a book and quill and run `/ghostwright export [slot]`. This replaces whatever was
written in the book.

**Import:** hold the book and run `/ghostwright import [slot]`. Or turn on ghost block viewing, hold `Left Ctrl`, open
the book and click the import button.

If you don't pick a slot, both use the one you're on. Blocks land at the exact coordinates they were exported from, so
import in the same dimension.

**Only want part of a build?** You'll need a real book and quill in your hotbar.

1. Hold the book and quill in ghost mode.
2. Left-click one corner and right-click the other. Middle-click makes the box bigger.
3. Press `N`, click **Select box**, then **Write to book**.

This one does send the book to the server.

#### Co-op

Got friends with Ghostwright on the same server? You can build together:

1. Open Co-op in the `N` menu and click a player, or run `/ghostwright invite <player>`.
2. They accept in chat.
3. When you're done, run `/ghostwright leave`.

If you can't connect, run `/ghostwright nat` to check your network. You can't switch slots while you're linked.

Co-op connects you straight to the other players over UDP, so here's what gets shared:

- **Players you link with can see your public IP address.** Only link with people you trust with it.
- The invite goes through chat, using `/msg` by default. Server staff may be able to see those messages, but they only
  contain public keys and encrypted data.
- To find your address, Ghostwright asks a public STUN server, so that server sees your IP too. It uses
  `stun.l.google.com` first, then `stun.cloudflare.com`.

None of this starts until you send an invite, accept one or run the network check.

#### Axiom and Buildprint

- **Axiom:** in ghost mode, its tools edit your ghost blocks. They keep their own undo history. You can also turn an Axiom
  placement into ghost blocks from the `N` menu.
- **Buildprint:** you can save your ghost edits as a blueprint.

## For developers

### Build and run

```sh
./gradlew build       # compile, test and write the jar to build/libs/
./gradlew runClient   # start Minecraft with the mod
./gradlew checkLink   # run one smoke test; build.gradle lists them all
```

You need Java 21 or newer to start Gradle. If you don't have Java 25, Gradle downloads it for you.

Axiom and Buildprint are only used for compiling and never get bundled. If you want to test with them or Mod Menu, put
their jars in `run/mods/`.

### Code layout

The code is in `src/main/java/dev/ghostwright/`:

| Path | What's in it |
|---|---|
| Top level | Ghost mode, layers, saving, undo and placement |
| `axiom/` | Axiom support |
| `config/` | Settings and the settings screen |
| `coop/` | Player-to-player links |
| `mixin/` | Hooks into Minecraft and Axiom |
| `render/` | Ghost block drawing |
| `ui/` | Menus and on-screen panels |

Smoke tests are in `src/smoke/`. Each one is a plain `main` method that throws if something's wrong.

## License

[MIT](LICENSE)
