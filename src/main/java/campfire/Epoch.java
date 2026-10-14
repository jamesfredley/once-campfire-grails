package campfire;

/**
 * Identity of the database as this process can see it.
 * {@code dataVersion} moves when another SQLite connection commits.
 * {@code writes} moves when this process commits, which does not change
 * {@code dataVersion} on the connection that performed the write.
 */
public record Epoch(long dataVersion, long writes) {
    public boolean same(Epoch other) {
        return dataVersion == other.dataVersion && writes == other.writes;
    }
}
