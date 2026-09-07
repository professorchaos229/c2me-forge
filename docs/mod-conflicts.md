# Mod conflicts observed on the real pack

From booting the full 283-mod Amarena set on Forge 47.4.16. Only conflicts actually seen at
runtime are listed; this is not an audit of what might conflict.

## `betterchunkloading` loses its view-distance patch to `c2me-notickvd`

```
InvalidInjectionException: @At("INVOKE") on DistanceManager::onSetViewDistance with priority 200
cannot inject into DistanceManager::m_140777_(I)V merged by
com.ishland.c2me.notickvd.mixin.MixinChunkTicketManager with priority 1100
```

Not fatal — the server boots and generates normally. What it means is that
`betterchunkloading`'s view-distance handling **does not run**, because C2ME's notickvd module has
already merged its own version of that method at a higher priority (1100 vs 200).

This is a genuine overlap rather than a bug on either side: both mods exist to change how view
distance drives chunk tickets, and notickvd replaces that machinery wholesale. Running both means
one of them is inert, and the priority decides which.

**Options, in order of preference:**

1. Remove `betterchunkloading`. notickvd covers the same ground and is the one actually in effect.
2. Disable C2ME's notickvd module in its config, if `betterchunkloading`'s specific behaviour is
   wanted. Note this also gives up no-tick view distance.

Leaving it as-is is survivable — nothing breaks, one mod is simply doing nothing — but a pack that
ships a mod whose feature never runs is worth knowing about.

## Create: Structures Arise costs 5.4% of generation, to logging

`create_structures_arise-176.49.48` ships `DynamicRandomSpreadStructurePlacement`, which re-reads
its Forge config on every placement check and emits a DEBUG line per read. Forge writes DEBUG to
`logs/debug.log`, so twelve worldgen threads end up serialised on one log appender. Measured on a
1024-chunk run: 32.99 s, 94.8% of a 160 MB debug log, **5.4% of all chunk generation**. Full
working in `structure-starts-cost.md`.

Nothing is broken — it is pure overhead — but it is the largest single avoidable cost measured on
this pack.

### Mitigation, no mod changes needed

Silence that one logger. There is no command-line switch for a single logger, so
`tools/quiet_logger.py` takes Forge's own `log4j2.xml` out of the installed fmlloader jar, inserts
the override, and writes `log4j2-quiet.xml` beside the server:

```bash
py tools/quiet_logger.py /path/to/server createstructuresarise.CreateStructuresAriseMod
```

Then launch with:

```bash
java -Dlog4j.configurationFile=log4j2-quiet.xml @libraries/net/minecraftforge/forge/1.20.1-47.4.16/win_args.txt --nogui
```

It is generated rather than committed because the file belongs to a specific Forge version, and
quietly using a stale one would change more of the logging than intended. The inserted line is:

```xml
<Logger name="createstructuresarise.CreateStructuresAriseMod" level="INFO" additivity="false"/>
```

`INFO` rather than `OFF`, so a real warning from the mod still shows; only the per-call debug
chatter goes.

Measured effect, same jar, same seed, same region:

| | before | after |
|---|---|---|
| that placement check | 32.99 s @ 278.3 µs | 0.34 s @ 2.8 µs |
| `structure_starts` | 248.06 s | 220.00 s |
| total generation | 617.93 s | **584.25 s** |

It only turns off debug logging for that one class, so nothing else in the log changes.

On a client, the same file works — pass `-Dlog4j.configurationFile=...` in the launcher's JVM
arguments.

### Should C2ME work around it instead?

Considered and declined. C2ME could mixin into `DynamicRandomSpreadStructurePlacement` and cache
the resolved config per world, which would fix it for everyone without waiting on the mod.

The arithmetic says no. Once the logging is silenced the class costs **0.34 s of 584 s — 0.06%**,
and a config cache could recover at most the part above vanilla's 312 ns, so about **0.3 s, 0.05%
of generation**. Against that: C2ME would carry a mixin into a third-party class it does not own,
which breaks whenever that mod refactors, and which has to be maintained forever for a twentieth
of a percent.

The log4j override already captures 98% of the available win with no coupling at all. That is the
right place for this fix to live.

### The real fix belongs in the mod

Resolve the config once when the structure set is loaded rather than per call, and drop the
per-read debug line — or guard it behind `LOGGER.isDebugEnabled()` so the string arguments are not
built either. Worth reporting upstream: any pack running this mod on multithreaded worldgen pays
this, and the cost scales with worker count.

## POI data mismatches during generation

Every 1024-chunk generation on this pack logs about fifty of these:

```
[Server thread/ERROR] [minecraft/PoiSection]: POI data mismatch: never registered at BlockPos{...}
```

`PoiSection` throws it when a point of interest -- a villager workstation, a bed, a portal block --
is removed from a section that never had it registered. It is the point-of-interest index
complaining, not chunk data.

**Not caused by anything in this port.** Measured both ways on the same seed and region:

| | POI mismatches | server-thread errors |
|---|---|---|
| height cache on | 50 | 50 |
| height cache off | 49 | 50 |

Identical within noise, so it is pre-existing. It had simply never been counted: every earlier
verification in this repository grepped for injection failures and boot success, not for
`[Server thread/ERROR]`.

**It does not damage the world.** Reloading the generated region is clean -- 0 POI mismatches, the
chunks come back from disk (boot 21.7s against 43.7s to generate them), and block checks pass. So
the errors are confined to generation, which fits a race in POI bookkeeping while chunks are built
in parallel rather than corrupted saved state.

Worth reporting upstream if it can be tied to a specific mod's feature placement; fifty errors per
thousand chunks is noisy enough to hide a real one.

## Watch list

The plan flagged these as touching chunk loading; none produced a runtime conflict in this boot,
which is evidence of absence only for the code paths a boot plus a 1024-chunk generation exercises:

- `create_power_loader`
- Voxy
- Distant Horizons — active server-side here; it spins up its own world-gen queues per dimension
  at startup. It did not interfere with the timing measurements, but it is doing work of its own
  and should be accounted for in any throughput comparison.
- ModernFix
