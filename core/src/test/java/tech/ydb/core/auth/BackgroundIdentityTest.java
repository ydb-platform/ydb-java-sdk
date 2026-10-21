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

    @Before
    public void init() {
        Mockito.when(clock.instant()).thenReturn(now);
    }

    @Test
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
