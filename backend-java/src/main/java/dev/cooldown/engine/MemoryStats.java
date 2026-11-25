package dev.cooldown.engine;

public record MemoryStats(int clientsTracked, long totalEntriesStored, double avgEntriesPerClient) {
}
