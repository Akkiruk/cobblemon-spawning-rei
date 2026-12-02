# Special spawn sources

CobbleDex reads `data/<namespace>/special_obtainment/*.json` from mods and datapacks. Every entry shows on the
Pokémon's Obtainment tab. Give it a `kind` and it also shows on the Spawn tab: as a row on the "Where to find it"
page, filed under its region and place, and on a "Special encounters" page of its own.

Use it for the things a spawn pool can't describe, like a gift from an NPC, an in-game trade or a scripted
spawn at a landmark.

## Format

A file can hold one entry, an array of entries, or an object with an `entries` array.

```json
{
  "pokemon": "eevee",
  "kind": "gift",
  "biome": "#mymod:place/kanto/celadon",
  "level": 5,
  "description": "mymod.gift.eevee"
}
```

| Field | Needed | What it does |
|---|---|---|
| `pokemon` | yes | Species id, like `eevee` or `cobblemon:eevee`. |
| `kind` | no | `gift`, `trade`, `event` (a scripted spawn somewhere) or `static` (one fixed Pokémon). Leave it out and the entry only shows on the Obtainment tab, like it always did. |
| `method` | without `kind` | Free word for the Obtainment tab (`altar`, `shrine`, `quest`, `npc`...). With a `kind` it defaults to the kind. |
| `biome` | no | Biome id or `#tag` where it happens. Used to put it under the right region and name the place. |
| `structure` | no | Structure id, if it happens in one. |
| `dimension` | no | Dimension id, like `minecraft:the_nether`. |
| `level` | no | A number or a range like `"30-40"`. |
| `description` | no | Plain text or a lang key. A key that has a translation gets translated. |
| `notes` | no | Array of extra lines, plain text or lang keys. |
| `items` | no | Item ids it needs, shown with their icons. |
| `block` | no | Block it needs you to use. |
| `form` | no | Form aspects, like `alolan`, when it gives a specific form. |

Unknown `kind` values are ignored, so the entry falls back to a plain Obtainment entry (it then needs a `method`).

## How places get their names

Nothing is hardcoded per modpack. A biome id with a folder, like `mymod:kanto/celadon`, goes under the heading
from the lang key `biome.mymod.kanto` (or "Kanto" when there is none) and is named by its normal biome lang key
`biome.mymod.kanto.celadon`. A biome without a folder goes under the name of the mod that adds it. A `#tag` whose
biomes all have folders is opened up into those places; other tags show as a biome type, like "Forest".

The same names work in REI, EMI and JEI search, so searching "Celadon" finds the Pokémon you can get there.

## Servers

With the CobbleDex server companion on the server, players get the server's `special_obtainment` files, so
entries from a server-only datapack show up for them too.
