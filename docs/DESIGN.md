# LowTalk design

## Goals

1. **Dialogue is the product.** Not a quest engine with a dialogue tab.
   Writers should be able to make an NPC feel like a person: conditional
   greetings, memory of earlier choices, moods, hubs, secrets.
2. **One model, many doors.** A dialogue is a small tree of passages, lines,
   options and commands. The text format, the Asset Editor's form, the Passage
   Editor graph and the in-game editor are four ways to make the same tree,
   and none of them is the "real" one. Creators pick the door that suits
   them and can walk through another later.
3. **Native where possible.** Give items, change attitudes, start objectives,
   open barter shops, and trigger role actions using Hytale's own systems, so
   LowTalk content coexists with everything else on the server.
4. **Open.** MIT licensed, with an API other plugins can call and extend.
   Contributors sign a short CLA so the project can be relicensed or
   transferred as a whole if that ever makes sense.
5. **Deterministic.** No language model in the loop. Every line a player sees
   was written by a person.
6. **Idiomatic.** Written the way Hypixel writes their own plugins: codec
   defined config, ECS systems for entity hooks, custom UI pages, the
   standard logger and command base classes. If LowTalk were ever folded into
   the game, it should read like it was always there. No decompiled code is
   ever copied; only the public API is used.

## Non-goals

- A general quest journal or objective tracker. Hytale has objectives; other
  mods have journals. LowTalk hands out objectives and reads their state.
- A separate editing application. Every editing surface is one the game
  already has (its window system, its Asset Editor, its Node Editor), with a
  text file as the fallback that needs nothing at all.
- Client-side anything. Hytale streams server mods to players; LowTalk is a
  server plugin only.

## The landscape

At the time of writing there are two established options. NPC Dialog offers
linear pages with command buttons, edited in game, all rights reserved.
QuestLines Core offers a capable branching tree inside a large proprietary
quest engine. Neither is open source, neither treats dialogue as a craft, and
neither builds on Hytale's native objectives, attitudes, or shops. That is the
gap LowTalk aims at.

## Architecture

```
com.chromecide.lowtalk
  parser/     text -> AST. No Hytale imports. Fully unit tested.
  model/      AST types: Dialogue, Passage, Line, Option, Conditional, Command, Expr.
  runtime/    Interpreter: walks a passage for one player, evaluates expressions,
              produces "what to show next" and hands each effect to the host
              as it reaches it. No Hytale imports; effects and functions are
              interfaces.
  store/      Variable persistence: per player, per NPC, world. JSON files.
  hytale/     Everything that touches the server API:
                bindings (role / tag -> dialogue), the use-entity hook,
                effect implementations (give, take, shop, attitude, ...),
                function implementations (has, objective, attitude, ...),
                the dialogue window, commands.
  ui/         How a page says what it is showing, and how that gets drawn:
                a view model of named properties and lists, a layout that maps
                those names onto controls, and a renderer per backend.
  api/        LowTalkApi: register functions, commands, and listeners.
  LowTalkPlugin  wires it together.
```

The split matters: the parser and interpreter know nothing about Hytale, so
they can be tested with plain JUnit in milliseconds and could be reused by a
future editor or a command-line tool.

### Runtime model

A **Conversation** is one player talking to one NPC through one dialogue. It
holds a cursor (passage, statement index, pending options) and a temporary
variable scope. The interpreter advances the cursor until it reaches something
the player must see: a line, a set of options, an input box, or the end.

Every advance yields a **Step**:

- `Say(speaker, text)` show a line with a Continue button
- `Choose(prompt lines, options[])` show buttons
- `Ask(prompt, variable)` show a text box
- `Finish` close the window

plus the **Effects** the walk reached on the way. Effects are simple records
(`Give(item, n)`, `SetAttitude(a)`, `Jump(passage)`, ...) that the Hytale layer
executes on the world thread.

An effect runs where it is written, not after the walk. A live session
installs an `EffectSink`, and the interpreter hands each effect to it the
moment it reaches the command, so a condition below a command sees what the
command did — `<<give Food_Bread>>` and then `<<if has("Food_Bread")>>` takes
the true branch. A host that passes no sink, such as the headless `/lowtalk
test` runner or a unit test, gets the effects collected into the `Result`
instead and can decide whether to run them at all. Collecting them for
everyone was the original design, and it was wrong: it meant every condition
in a passage was evaluated against the world as it stood before any of the
passage's commands ran.

Expressions are evaluated against a **Context** that exposes variables and
functions. Built-in functions live in the Hytale layer; plugins add more
through the API.

### Persistence

Variables are the only state. Three JSON files per world under the plugin's
data folder:

- `players/<uuid>/<npc uuid>.json` what one NPC knows about one player:
  bare `$variables`, visited passages, once keys
- `players/<uuid>.json` `$player.` variables that follow the player everywhere
- `npcs/<uuid>.json` `$npc.` variables and the NPC's tags
- `world.json` `$world.` variables

Writes are batched and atomic (write to a temp file, then move). A
conversation ending, a server save, and a shutdown all flush.

### Binding dialogues to NPCs

1. **By role.** `npc: Kweebec_Merchant` applies to every NPC of that role.
   Cheap, needs no in-world setup, right for shopkeepers and guards.
2. **By tag.** `npc: @elder` applies to NPCs an admin has tagged with
   `/lowtalk tag elder` while looking at them. Tags are stored by entity UUID
   in `npcs/<uuid>.json`. Right for unique characters.
3. **By command.** `/lowtalk open <dialogue> [player]` starts a dialogue from
   anywhere, for cutscenes, signs, or other plugins.

If several dialogues bind the same NPC, the one with a matching `start when`
guard wins, then the most specific binding (tag beats role).

### Interaction

LowTalk hooks the same use-entity event as the NPC's native interaction and
only acts when a dialogue is bound to that NPC; every other NPC keeps its
default behaviour untouched. For bound NPCs the mode is configurable:

- `replace` (default): the interact key opens the dialogue and the native use
  (shop, etc.) does not run. A dialogue reaches the shop with `<<shop>>`, so
  the store is one choice away rather than gone.
- `crouch`: crouch and use opens the dialogue, plain use keeps the native
  behaviour. For servers that want dialogue as an extra layer only.

### The window

A server-driven custom UI page: title, an optional portrait area, the current
line, and a row of buttons. Options render as buttons; lines get a single
Continue. Text input uses a text field and an OK button, with Enter handled.
The same page is reused across steps to avoid flicker; only the changed
elements are updated. Movement is frozen while a page is open, which is the
right feel for a conversation.

### How a page is drawn

Pages do not name controls. A page answers one question — given where it is,
what should be on screen? — by filling in a view model of named properties and
lists. A layout, one per page, is the only place that says which control
carries which value. A renderer walks the two and draws the result.

The model remembers what changed since the last draw, so a step sends only the
difference. That is also the one way a page can be wrong without anything
noticing, so the rules are pinned down by tests: an unchanged value is not
re-sent; text and choices compare by value; values that cannot be compared are
refused outright. Two of the server's own types — its message type and its
dropdown entry type — have no equality, so holding either would quietly re-send
everything on every draw. The model refuses them and the renderer builds them at
the last moment instead.

Three things the model has to be told, because it cannot see them:

- A box the player is typing in is seeded once and then left alone; rewriting
  its value moves the caret.
- A control the player can change with nothing bound to its change event drifts
  away from the model, so a page that wants it back at a known value has to say
  so.
- A single field of a single row can be changed without redrawing the list, for
  the editor's argument lists, which narrow on every keystroke.

Why the indirection: the client's interface is moving to a different UI stack,
and a server-driven form of it is coming. Everything above this line — the
model, the page logic, the commands — is the same shape in both. Keeping the
control names in one place per page means that move is a second renderer and a
second set of layouts, not a rewrite of every page.

#### What the serverside Noesis spike established, and why it is gone

A spike of that second renderer was written against 0.7.0-pre.5, the build that
first shipped the server API for serverside Noesis UI. It was never shipped and
nothing outside its own package ever referenced it. It has been deleted, because
on 0.8.0-pre the API it called is sealed: the view-model type registry is a
package-private class and all three of the UI module's registration methods are
package-private, so a mod has no route to register a view-model type at all. The
feature also still refuses to start unless the server is launched with
`hytale.serverside_ui_preview` set. Keeping 300 lines that cannot compile against
the line we are moving to, for an API its owners have closed, would be defending
a bespoke thing past its usefulness.

What it found is the part worth keeping, and it is all about our model rather
than their API, so it survives the deletion:

- **The model maps across.** A named property becomes a data-context property, a
  list becomes a native list, and a row's template name becomes the row's own
  view-model *type* — which is how Noesis picks a template per row. The template
  idea was right, and it is native there rather than something we emulate.
- **Paths replace selectors.** Setting a value takes a view-model path such as
  `Nested.Name` or `List[3].Name`, not a control selector. `setItemField`, which
  exists for the editor's argument lists, translates straight to an indexed path.
- **Rich text works.** Text carrying a translation or a colour becomes a
  formatted message, which is the one thing the current custom-UI documents can
  never do from the server.
- **`seedProperty` and `resend` are not workarounds.** Two-way binding does not
  remove them, because nothing sends a property back: the only inbound traffic is
  a command carrying one parameter, so the server still cannot know what a player
  has typed into a box. They are inherent, not a patch over the old stack.
- **Pools and the hand-computed box do disappear.** Lists are native and the
  layout sizes itself, so two pieces of our scaffolding are theirs to do.
- **A surface is not a renderer.** The server's UI module owns the surface and
  asks it for a data context, so the lifecycle comes from above rather than from
  us. What ports is the model and the page logic — not the `UiRenderer` interface.
- **Still open:** a native list takes one declared item type while rows carry
  their own, so a list needs a base type from somewhere.

When the API opens, the renderer gets written against what Hypixel actually
ship, informed by the list above, rather than against a guess that has been
quietly rotting in the tree since 0.7.

One test reads every layout and checks each control it names against the
documents that declare it, and that each property belongs to that kind of
control. Addressing a control that is not there drops the client with no
message, so this is the difference between a typo caught in CI and a crash
reported by a player.

### Reloading

`/lowtalk reload` re-parses every file, reports errors with file and line, and
swaps the dialogue set atomically. Conversations already in progress keep the
old tree until they end.

## Authoring surfaces

Four ways in, one model out. The runtime never knows which was used.

- **In game.** The dialogue window itself in an editable mode, opened by a
  tool item on the NPC. It edits a draft of the model one scope at a time
  (a passage, an option's body, a branch), and saves by printing the model back
  to the file it came from. Everything is built from the game's custom-UI
  page mechanism; pickers reuse the same data sets the Asset Editor uses.
- **Asset Editor.** `.talk` is registered as a text asset type and the JSON
  form as a schema-backed asset store; both hot-load on save with problems
  reported as editor notifications.
- **Node Editor.** A data-driven workspace whose saved JSON is the asset.
- **Text.** The `.talk` format, below. The printer that writes it is the
  same one the in-game editor saves with, so the layout is canonical.

## The format

See [format.md](format.md). Design notes on the choices:

- **Yarn-like, not Yarn.** Yarn Spinner's shape (`==` passages, `->` options,
  `<<commands>>`) is familiar and reads well. We keep the shape and drop the
  parts that need a full language: no functions defined in dialogue, no
  arbitrary code, a small fixed expression grammar.
- **Speaker is optional.** Most lines belong to the NPC; making the speaker
  name mandatory is noise. `Name: text` covers the rest.
- **Hubs by default.** An option body that does not jump or end returns to
  the same options. This matches how most NPC conversations actually work and
  avoids a `<<jump self>>` on every branch.
- **Five variable scopes.** Local (player with NPC), player, NPC, world, and
  temporary. The bare form is the one writers reach for most, "this NPC
  remembers me", and explicit prefixes cover the rest.
- **Effects are commands, checks are functions.** `<<give>>` does something;
  `has()` asks something. Never the same word for both.

## Alignment with Hypixel's conventions

Observed in the shipped plugins and followed here:

- Config objects are plain classes with a `BuilderCodec`; the plugin calls
  `withConfig` in its constructor and `save()` in `setup()`.
- Entity hooks are `EntityEventSystem`s registered on the entity store
  registry, not ad hoc listeners.
- Windows are `InteractiveCustomUIPage`s with an event data codec; layouts
  are `.ui` files shipped in the asset pack.
- Commands extend the command base classes and declare arguments with
  `withRequiredArg` and friends, with permissions from `HytalePermissions`.
- Player-facing text goes through `Message`; console output through
  `HytaleLogger`.
- Asset-like data (dialogues) is loaded from files in the plugin folder and
  reloadable, the way NPC roles and objectives are.
- Custom UI pages bind their events once, when the page is built, and later
  updates only change text, values, and visibility. The built-in pages keep a
  fixed set of controls and toggle them rather than re-sending bindings;
  re-sending bindings on an update leaves the client with dead buttons.
  Dynamic lists exist in the built-in pages, but they are rebuilt together
  with a fresh page, not patched into a live one.
- Layout files (`.ui`) are hot-reloaded by the server while it runs, so
  layout changes never need a restart; only Java changes do.

## Safety and permissions

- Two roles. Creators (`lowtalk.creator`) author and test: open any dialogue
  by id, list, inspect and reset variables, run headless tests. Admins
  (`lowtalk.admin`, or `lowtalk.*` for both) operate the server: reload, tag
  NPCs, thaw, the test world. Players need no permission and can only reach a
  dialogue by using an NPC that an author bound it to. `reset` is deliberately
  not a player command: resetting your own memory is how once-only rewards
  would be farmed.
- `<<run>>` executes as the console. Only trusted people should edit dialogue
  files, which is already true of anything in the server folder.
- Text input is stored verbatim as a string variable and never executed.
  Interpolating it into `<<run>>` is rejected by the validator, and the runtime
  refuses it again as a backstop, along with any interpolated value that is
  not a plain name or id and any `[a|b]` variation.
- The validator warns when an option hands out a reward (`give`, positive
  `reputation`, `learn`, `objective`, `run`) and nothing stops the player
  picking it repeatedly: no `<<once>>`, no guard, no variable set, no `end`,
  no `take`.
- Dialogue files live in the server folder, not in player-reachable places.

## Roadmap

M1 to M5 below are done, as are the editing surfaces above (in-game editor,
Asset Editor text and form, Node Editor workspace), the NPC role components,
trigger volume effects, objective tasks and the Companions mod that
validates the API. What remains is listed in the changelog.

**M1, parser.** Lexer, parser, AST, validator with line-numbered errors. Unit
tests covering the whole format. `validate` Gradle task. No server code yet.

**M2, runtime and window.** Interpreter, lines, options, jumps, end,
conditionals, set, player variables, the window. Bind by role, open on
crouch-use. Enough to ship the merchant example.

**M3, effects and functions.** give, take, has, count, shop, attitude,
objective, anim, sound, run, input, once, visited. NPC and world scopes.
Tags and `/lowtalk tag`, `/lowtalk open`, `/lowtalk reload`, `/lowtalk vars`.

**M4, polish.** Portrait area, greyed options, per-dialogue interaction mode,
hour and chance functions, localisation of UI strings, documentation pass,
CurseForge listing.

**M5, API.** Public registration of functions, commands, and listeners.
Events for dialogue start, option chosen, dialogue end. Example integration
plugin.

## Open questions

- Should `start when` guards be evaluated on every open, or cached per player
  until a variable they read changes? Start with every open; it is cheap.
- ~~Do we want a `<<wait seconds>>` for timed lines?~~ Answered: yes, the
  client re-renders without user input, so `<<wait>>` ships. The catch worth
  knowing is that the rest of the passage runs only if the conversation is
  still open, so anything that has to happen must not sit after a wait.
- Portraits: Hytale UI can show textures from packs. Whether a dialogue can
  reference an NPC's own model render is unknown.
