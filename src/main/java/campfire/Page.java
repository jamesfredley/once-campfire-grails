package campfire;

public final class Page {
    public final byte[] raw;
    public final byte[] gzip;
    public final String contentType;
    public final String etag;

    public Page(byte[] raw, byte[] gzip, String contentType, String etag) {
        this.raw = raw;
        this.gzip = gzip;
        this.contentType = contentType;
        this.etag = etag;
    }
}
