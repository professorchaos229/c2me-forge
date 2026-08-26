# Tectonic 3.0.17 density-function bindings, checked against the actual jar

The plan flagged two Amarena-specific risks: that `ConfigConstant` had no upstream binding, and
that the other three bindings are written against a newer Tectonic than the pack ships. Both are
now checked directly against `tectonic-3.0.17-forge-1.20.1.jar` rather than assumed.

Tectonic 3.0.17 declares exactly four density functions, all records:

| class | accessors | binding |
|---|---|---|
| `ConfigConstant` | `value():double` | matches |
| `ConfigClamp` | `input()`, `min()`, `max()` — all `DensityFunction` | matches |
| `ConfigNoise` | `noise():NoiseHolder`, `shiftX()`, `shiftZ()`, `scale():double`, `multiplier():double`, `offset():double` | matches |
| `Invert` | `input():DensityFunction`, `min():double`, `max():double` | matches |

Two details that would each have silently disabled a binding:

**`min`/`max` mean different things in the two classes.** `ConfigClamp.min/max` return
`DensityFunction`; `Invert.min/max` return `double`. A `findVirtual` with the wrong return type
throws at class-init, the binding logs a warning and marks itself unavailable, and every graph
touching that function quietly drops to the interpreted path. The bindings have them right.

**`ConfigNoise.smootherScaling` does not exist in 3.0.17.** It is a later addition. The binding
looks it up in its own try/catch and assumes `false` when absent, rather than letting a missing
accessor fail the whole binding.

`Invert` was also checked for semantics, not just shape: its `transform` is `1.0 / x` and its
`compute` is `transform(input.compute(ctx))` with no clamping, so the emitter's
`DivNode(1.0, input)` is right. `min()`/`max()` are declared bounds returned from `minValue()`/
`maxValue()`, not applied to the result.

All four are registered from `McToAst`'s static initialiser under
`Config.enableBuiltinIntegrations` (default on), and all four classes are present in the jar
deployed to the pack.

## What happens to a function with no binding

It does not fail the graph. `McToAst.toAst` wraps anything unregistered in a `DelegateNode`,
which calls the original `DensityFunction` directly, so the compiler emits bytecode for the
parts it knows and delegates the rest **per node**. It logs once per type:

    warn_once: Generating DelegateNode for type: <class>

That line is the thing to grep for after a first boot with a new worldgen mod -- it names
exactly which density functions are not being compiled.
