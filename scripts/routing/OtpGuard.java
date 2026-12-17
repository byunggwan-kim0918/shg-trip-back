import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.Response;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.glassfish.jersey.internal.spi.ForcedAutoDiscoverable;
import org.glassfish.jersey.server.monitoring.ApplicationEvent;
import org.glassfish.jersey.server.monitoring.ApplicationEventListener;
import org.glassfish.jersey.server.monitoring.RequestEvent;
import org.glassfish.jersey.server.monitoring.RequestEventListener;

// OTP 2.8.1의 동기 Grizzly 작업자에서만 사용한다. ParallelRouting은 사용하지 않는다.
public final class OtpGuard implements ForcedAutoDiscoverable {
    @Override public void configure(FeatureContext context) {
        if (context.getConfiguration().getRuntimeType() == jakarta.ws.rs.RuntimeType.SERVER) {
            context.register(new Gate());
        }
    }

    @PreMatching
    public static final class Gate implements ContainerRequestFilter, ApplicationEventListener {
        private volatile String starting = System.getProperty("shg.otp.starting");
        private final int limit = Integer.getInteger("shg.otp.slots", 1);
        private final Semaphore active = new Semaphore(limit, true);
        // 작업자 하나는 대기열이 찼을 때도 취소를 받을 수 있어야 한다.
        private final Semaphore admitted = new Semaphore(4);
        private final ConcurrentMap<String, Work> calls = new ConcurrentHashMap<>();
        private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("otp-deadline").factory());

        public Gate() {
            timer.setRemoveOnCancelPolicy(true);
            if (limit < 1 || limit > 3) throw new IllegalArgumentException("slots");
        }

        @Override public void filter(ContainerRequestContext req) {
            String path = req.getUriInfo().getPath();
            if (!path.equals("gtfs/v1") && !path.equals("gtfs/v1/")) return;
            String cancel = req.getHeaderString("X-SHG-Cancel");
            if (cancel != null) {
                Work work = calls.get(cancel);
                if (work != null) work.cancel("cancelled");
                req.abortWith(Response.noContent().build());
                return;
            }
            String raw = req.getHeaderString("X-SHG-Deadline-Ms");
            long deadline;
            try {
                deadline = raw == null ? System.currentTimeMillis() + 10000 : Long.parseLong(raw);
            } catch (NumberFormatException invalid) {
                req.abortWith(Response.status(400).build());
                return;
            }
            if (deadline <= System.currentTimeMillis()) {
                reject(req, "expired");
                return;
            }
            String marker = starting;
            if (marker != null) {
                if (!java.nio.file.Files.notExists(java.nio.file.Path.of(marker))) {
                    reject(req, "starting");
                    return;
                }
                starting = null;
            }
            if (!admitted.tryAcquire()) {
                reject(req, "queue-full");
                return;
            }
            String id = req.getHeaderString("X-SHG-Call");
            Work work = new Work(id);
            req.setProperty("shg.work", work);
            if (id != null && calls.putIfAbsent(id, work) != null) {
                req.abortWith(Response.status(409).build());
                return;
            }
            try {
                long remaining = Math.min(10000, deadline - System.currentTimeMillis());
                if (raw != null) work.timeout = timer.schedule(() -> work.cancel("queue-deadline"),
                        remaining, TimeUnit.MILLISECONDS);
                work.acquired = active.tryAcquire(remaining, TimeUnit.MILLISECONDS);
                if (Thread.currentThread().isInterrupted()) reject(req, work.interruptionReason());
                else if (!work.acquired || System.currentTimeMillis() >= deadline) reject(req, "queue-deadline");
            } catch (InterruptedException interrupted) {
                reject(req, work.interruptionReason());
            }
        }

        private static void reject(ContainerRequestContext req, String reason) {
            req.abortWith(Response.status(503).header("X-SHG-Guard", reason).build());
        }

        @Override public void onEvent(ApplicationEvent event) {}
        @Override public RequestEventListener onRequest(RequestEvent request) {
            return event -> {
                switch (event.getType()) {
                    case RESOURCE_METHOD_FINISHED, ON_EXCEPTION, FINISHED -> {
                        if (event.getContainerRequest().getProperty("shg.work") instanceof Work work) work.finish();
                    }
                    default -> {}
                }
            };
        }

        // 늦게 도착한 취소 신호가 같은 작업자의 다음 요청을 끊지 않도록 종료와 직렬화한다.
        private final class Work {
            final String id;
            final Thread owner = Thread.currentThread();
            boolean finished, acquired;
            private volatile String interruption;
            ScheduledFuture<?> timeout;
            Work(String id) { this.id = id; }
            synchronized void cancel(String reason) {
                if (finished || interruption != null) return;
                interruption = reason;
                owner.interrupt();
            }
            String interruptionReason() {
                String reason = interruption;
                return reason == null ? "interrupted" : reason;
            }
            synchronized void finish() {
                if (finished) return;
                finished = true;
                if (timeout != null) timeout.cancel(false);
                if (id != null) calls.remove(id, this);
                if (interruption != null && Thread.currentThread() == owner) Thread.interrupted();
                if (acquired) active.release();
                admitted.release();
            }
        }
    }
}
