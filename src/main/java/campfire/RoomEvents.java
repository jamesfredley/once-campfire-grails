package campfire;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * In-process fanout for one room. A post offers the rendered message to each
 * open stream and never waits on a slow reader.
 */
public final class RoomEvents {
    /** Tells one stream to close so the browser reconnects and reads the room from the database. */
    public static final String RESYNC = "\u0000";

    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<BlockingQueue<String>>> rooms = new ConcurrentHashMap<>();

    public Subscription subscribe(long roomId) {
        ArrayBlockingQueue<String> queue = new ArrayBlockingQueue<>(32);
        rooms.computeIfAbsent(roomId, id -> new CopyOnWriteArrayList<>()).add(queue);
        return new Subscription(roomId, queue);
    }

    public void unsubscribe(Subscription subscription) {
        CopyOnWriteArrayList<BlockingQueue<String>> listeners = rooms.get(subscription.roomId);
        if (listeners != null) {
            listeners.remove(subscription.queue);
        }
    }

    public void publish(long roomId, String html) {
        CopyOnWriteArrayList<BlockingQueue<String>> listeners = rooms.get(roomId);
        if (listeners == null) {
            return;
        }
        for (BlockingQueue<String> queue : listeners) {
            if (queue.offer(html)) {
                continue;
            }
            queue.clear();
            while (!queue.offer(RESYNC)) {
                queue.clear();
            }
        }
    }

    public static final class Subscription {
        private final long roomId;
        private final BlockingQueue<String> queue;

        private Subscription(long roomId, BlockingQueue<String> queue) {
            this.roomId = roomId;
            this.queue = queue;
        }

        public String poll(long timeout, TimeUnit unit) throws InterruptedException {
            return queue.poll(timeout, unit);
        }
    }
}
