package tech.ydb.core.grpc;

import java.time.Duration;

import org.junit.Assert;
import org.junit.Test;

/**
 *
 * @author Aleksandr Gorshenin
 */
public class GrpcTransportBuilderTest {
    private final static String YDB = "grpcs://some-host:3456/database";

    @Test
    public void defaultValuesTest() {
        GrpcTransportBuilder builder = GrpcTransport.forConnectionString(YDB);

        Assert.assertEquals("/database", builder.getDatabase());
        Assert.assertEquals("some-host:3456", builder.getEndpoint());
        Assert.assertNull(builder.getCert());
        Assert.assertEquals(GrpcTransportBuilder.InitMode.SYNC, builder.getInitMode());
        Assert.assertNotNull(builder.getManagedChannelFactory());
        Assert.assertEquals(Duration.ofSeconds(5), builder.getChannelShutdownTimeout());
    }

    @Test
    public void balancingSettingsTest() {
        BalancingSettings def = GrpcTransport.forConnectionString(YDB).getBalancingSettings();
        Assert.assertNotNull(def);
        Assert.assertEquals(BalancingSettings.Policy.USE_ALL_NODES, def.getPolicy());
        Assert.assertNull(def.getPreferableLocation());

        @SuppressWarnings("deprecation")
        BalancingSettings localDc = GrpcTransport.forConnectionString(YDB)
                .withLocalDataCenter("ca").getBalancingSettings();
        Assert.assertNotNull(localDc);
        Assert.assertEquals(BalancingSettings.Policy.USE_PREFERABLE_LOCATION, localDc.getPolicy());
        Assert.assertEquals("ca", localDc.getPreferableLocation());

        BalancingSettings detect = GrpcTransport.forConnectionString(YDB)
                .withBalancingSettings(BalancingSettings.detectLocalDs()).getBalancingSettings();
        Assert.assertNotNull(detect);
        Assert.assertEquals(BalancingSettings.Policy.USE_DETECT_LOCAL_DC, detect.getPolicy());
        Assert.assertNull(detect.getPreferableLocation());

        @SuppressWarnings("deprecation")
        BalancingSettings mixed = GrpcTransport.forConnectionString(YDB)
                .withBalancingSettings(BalancingSettings.detectLocalDs())
                .withLocalDataCenter("ca")
                .getBalancingSettings();

        Assert.assertNotNull(mixed);
        Assert.assertEquals(BalancingSettings.Policy.USE_DETECT_LOCAL_DC, mixed.getPolicy());
        Assert.assertNull(mixed.getPreferableLocation());
    }

    @Test
    public void channelShutdownTimeoutTest() {
        GrpcTransportBuilder builder = GrpcTransport.forConnectionString(YDB);

        Exception ex1 = Assert.assertThrows(IllegalArgumentException.class,
                () -> builder.withChannelShutdownTimeout(Duration.ZERO));
        Exception ex2 = Assert.assertThrows(IllegalArgumentException.class,
                () -> builder.withChannelShutdownTimeout(Duration.ofSeconds(5).negated()));
        Exception ex3 = Assert.assertThrows(IllegalArgumentException.class,
                () -> builder.withChannelShutdownTimeout(Duration.ofHours(1).plusNanos(1)));
        Exception ex4 = Assert.assertThrows(IllegalArgumentException.class,
                () -> builder.withChannelShutdownTimeout(Duration.ofMillis(Long.MAX_VALUE)));

        Assert.assertEquals("withChannelShutdownTimeout must be greater than 0 and at most 1 hour", ex1.getMessage());
        Assert.assertEquals("withChannelShutdownTimeout must be greater than 0 and at most 1 hour", ex2.getMessage());
        Assert.assertEquals("withChannelShutdownTimeout must be greater than 0 and at most 1 hour", ex3.getMessage());
        Assert.assertEquals("withChannelShutdownTimeout must be greater than 0 and at most 1 hour", ex4.getMessage());

        builder.withChannelShutdownTimeout(Duration.ofMinutes(10));
        Assert.assertEquals(Duration.ofSeconds(600), builder.getChannelShutdownTimeout());

        builder.withChannelShutdownTimeout(Duration.ofHours(1));
        Assert.assertEquals(Duration.ofHours(1), builder.getChannelShutdownTimeout());
    }
}
