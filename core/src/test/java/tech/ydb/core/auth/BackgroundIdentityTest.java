package tech.ydb.core.auth;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;


public class BackgroundIdentityTest {
    private final Clock clock = Mockito.mock(Clock.class);
    private final BackgroundIdentity.Rpc rpc = Mockito.mock(BackgroundIdentity.Rpc.class);

    // Wednesday, June 1, 2022 00:00:00 UTC
    private final Instant now = Instant.ofEpochSecond(1654041600);
    private final AtomicReference<Instant> currentTime = new AtomicReference<>(now);

    @Before
    public void init() {
        Mockito.when(clock.instant()).thenAnswer(invocation -> currentTime.get());
        Mockito.when(rpc.getTimeoutSeconds()).thenReturn(10);
    }

    @Test
    public void retryFailsTest() {
        CompletableFuture<BackgroundIdentity.Rpc.Token> req1 = new CompletableFuture<>();
        CompletableFuture<BackgroundIdentity.Rpc.Token> req2 = new CompletableFuture<>();
        CompletableFuture<BackgroundIdentity.Rpc.Token> req3 = new CompletableFuture<>();
        CompletableFuture<BackgroundIdentity.Rpc.Token> req4 = new CompletableFuture<>();

        Mockito.when(rpc.getTokenAsync())
                .thenReturn(req1)
                .thenReturn(req2)
                .thenReturn(req3)
                .thenReturn(req4);

        BackgroundIdentity identity = new BackgroundIdentity(clock, rpc);
        req1.complete(new BackgroundIdentity.Rpc.Token("token-1", now.plusSeconds(3600), now.plusMillis(100)));
        Assert.assertEquals("token-1", identity.getToken());

        currentTime.set(now.plusMillis(101));
        Assert.assertEquals("token-1", identity.getToken()); // starts the first background refresh
        req2.completeExceptionally(new RuntimeException("first refresh failed"));
        Assert.assertEquals("token-1", identity.getToken()); // schedules a retry 450–899 ms later
        Assert.assertEquals("token-1", identity.getToken()); // repeated reads do not retry immediately
        Mockito.verify(rpc, Mockito.times(2)).getTokenAsync();

        currentTime.set(now.plusMillis(551)); // minimum delay is 450 ms; the deadline comparison is strict
        Assert.assertEquals("token-1", identity.getToken());
        Mockito.verify(rpc, Mockito.times(2)).getTokenAsync();

        currentTime.set(now.plusMillis(1001)); // 900 ms guarantees the first retry deadline has passed
        Assert.assertEquals("token-1", identity.getToken()); // starts the second refresh
        req3.completeExceptionally(new RuntimeException("second refresh failed"));
        Assert.assertEquals("token-1", identity.getToken()); // schedules a 900–1799 ms backoff
        Mockito.verify(rpc, Mockito.times(3)).getTokenAsync();

        currentTime.set(now.plusMillis(1900)); // 899 ms after failure is below the second backoff minimum
        Assert.assertEquals("token-1", identity.getToken());
        Mockito.verify(rpc, Mockito.times(3)).getTokenAsync();

        currentTime.set(now.plusMillis(2801)); // 1800 ms guarantees the second retry deadline has passed
        Assert.assertEquals("token-1", identity.getToken()); // starts the third refresh
        req4.complete(new BackgroundIdentity.Rpc.Token("token-2", now.plusSeconds(7200), now.plusMillis(5000)));
        Assert.assertEquals("token-2", identity.getToken());
        Mockito.verify(rpc, Mockito.times(4)).getTokenAsync();
    }

    @Test
    public void retryDelayStartsFromFailureTest() {
        CompletableFuture<BackgroundIdentity.Rpc.Token> req1 = new CompletableFuture<>();
        CompletableFuture<BackgroundIdentity.Rpc.Token> req2 = new CompletableFuture<>();
        CompletableFuture<BackgroundIdentity.Rpc.Token> req3 = new CompletableFuture<>();

        Mockito.when(rpc.getTokenAsync())
                .thenReturn(req1)
                .thenReturn(req2)
                .thenReturn(req3);

        BackgroundIdentity identity = new BackgroundIdentity(clock, rpc);
        req1.complete(new BackgroundIdentity.Rpc.Token("token-1", now.plusSeconds(3600), now.plusMillis(100)));
        Assert.assertEquals("token-1", identity.getToken());

        currentTime.set(now.plusMillis(101));
        Assert.assertEquals("token-1", identity.getToken()); // starts the first background refresh
        req2.completeExceptionally(new RuntimeException("first refresh failed"));

        currentTime.set(now.plusMillis(1101)); // the first retry delay (450-899 ms) has passed since the failure
        Assert.assertEquals("token-1", identity.getToken()); // starts the retry immediately
        Mockito.verify(rpc, Mockito.times(3)).getTokenAsync();
    }

    @Test(timeout = 30_000)
    public void interruptedGetTokenDoesNotBreakIdentity() throws InterruptedException {
        CompletableFuture<BackgroundIdentity.Rpc.Token> f1 = new CompletableFuture<>();
        Mockito.when(rpc.getTokenAsync()).thenReturn(f1);

        BackgroundIdentity identity = new BackgroundIdentity(clock, rpc);

        AtomicReference<Throwable> caught = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            try {
                identity.getToken();
            } catch (Throwable th) {
                caught.set(th);
            }
        });

        // the login never answers, so the reader blocks in the sync state and gets interrupted there
        reader.start();
        // the reader may not have reached the await yet, interrupting early is handled the same way
        reader.interrupt();
        reader.join();

        Assert.assertNotNull("interrupted getToken must report a failure", caught.get());
        Assert.assertTrue(caught.get().getClass() == RuntimeException.class);
        Assert.assertEquals("authentication update was interrupted", caught.get().getMessage());

        // the identity must recover once the login completes
        f1.complete(new BackgroundIdentity.Rpc.Token("token-value", now.plusSeconds(3600), now.plusSeconds(1800)));

        Assert.assertEquals("token-value", identity.getToken());
    }
}
