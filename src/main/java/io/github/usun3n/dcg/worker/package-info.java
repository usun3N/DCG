/**
 * Worker process (spec §3.3): install (server jar, Forge --installServer, EULA consent), launch with the server's mod set and worldgen bundle, and the {@code -Ddcg.mode=worker} side that generates chunks to a target status and serializes them.
 */
package io.github.usun3n.dcg.worker;
