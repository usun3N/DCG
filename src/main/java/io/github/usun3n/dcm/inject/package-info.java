/**
 * Injection of worker results into the server world (spec §3.5): the only path by which worker output becomes world data. Checks lease, absence of ChunkHolders and input digests on the main thread, then writes through ChunkMap's IOWorker.
 */
package io.github.usun3n.dcm.inject;
