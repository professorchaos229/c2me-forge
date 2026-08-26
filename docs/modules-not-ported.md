# The three modules that are not ported, and what each would need

Ten of the thirteen modules with 1.20.1 counterparts are ported, build, pass both mixin
checkers, and boot. These three are not, and none of them is a matter of finishing the naming
pass -- each is built on an API that arrived after 1.20.1.

## c2me-rewrites-chunkio

"An alternative chunk IO system focused on overall throughput."

Built on the **1.20.5 storage refactor**: `StorageKey`, `ChunkPosKeyedStorage`,
`RecreatedChunkStorage`, `RecreationStorage`. 1.20.1 has `ChunkStorage` and `RegionFileStorage`
with a different shape and no storage keys at all, so there is nothing to rename these onto --
the module would have to be rewritten against the older storage, not translated.

`c2me-opts-chunkio` **is** ported, and it carries the parts that do have 1.20.1 shapes: the
pending-write cache limit and the sync-write flag.

## c2me-rewrites-chunk-serializer

"Optimizations related to chunk serialization."

Writes chunk NBT straight to bytes, skipping the intermediate `CompoundTag`, via its own
`NbtWriter` plus `sun.misc.Unsafe` and reflection. It is written against 1.21's
`SerializedChunk`, a record describing a chunk's saved form; 1.20.1's `ChunkSerializer` is a set
of static methods with no such type, so the serializer would have to be re-derived field by
field against 1.20.1's chunk NBT.

That is the risk, not the effort: a byte-writer that disagrees with the reader in any field
produces corrupt saves, and it would not necessarily fail loudly. Serialization is also not
where the time goes right now -- generation was, and that is fixed. The async-write path this
module complements is already ported, in `c2me-rewrites-chunk-system`'s `async_serialization`
package.

## c2me-client-uncapvd

"Client-side module for modifying maximum view distance."

Three separate blockers, and what is left after removing them is thin:

- `Options.getSyncedOptions()` and `SyncedClientOptions` are 1.20.2+. 1.20.1 keeps the client's
  options as individual fields and sends `ServerboundClientInformationPacket`.
- Its Sodium and VulkanMod integrations target **Fabric-only mods**. Forge's counterparts are
  Embeddium/Rubidium, which are different classes -- those mixins could never apply here.
- Its main path drives the extended-render-distance protocol, which is not ported for the
  reasons in `NoTickVDInitializer` (the 1.20.2 configuration phase).

What ports cleanly is raising the render-distance slider's cap and clamping the view distance
written into the packet. That is worth doing if someone wants render distances above 32, but it
needs Embeddium-specific work to be useful alongside the shader mods people actually run on
Forge, so it is left out rather than shipped half-working.

## What this costs

Nothing in the server-side generation path, which is what the port is for. The two chunkio
modules are I/O throughput optimisations on top of a chunk system that already writes
asynchronously; uncapvd is a client-side slider limit.
