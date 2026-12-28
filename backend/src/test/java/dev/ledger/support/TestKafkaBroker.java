package dev.ledger.support;

import kafka.server.KafkaConfig;
import kafka.server.KafkaRaftServer;
import org.apache.kafka.common.utils.Time;

import java.io.IOException;
import java.io.PrintStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * A real single-node KRaft Kafka broker on fixed ports, started and stopped inside the test JVM.
 * Stopping and starting it again on the same ports and log directory is a genuine broker outage
 * and recovery from the application's point of view.
 */
public final class TestKafkaBroker {

    private static final String CLUSTER_ID = "bGVkZ2VyLXRlc3QtY2x1cw";

    private final int port;
    private final int controllerPort;
    private final Path dir;
    private KafkaRaftServer server;

    public TestKafkaBroker() {
        this.port = freePort();
        this.controllerPort = freePort();
        try {
            this.dir = Files.createTempDirectory("ledger-test-kafka");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public String bootstrap() {
        return "localhost:" + port;
    }

    private Properties props() {
        Properties p = new Properties();
        p.put("process.roles", "broker,controller");
        p.put("node.id", "1");
        p.put("controller.quorum.voters", "1@localhost:" + controllerPort);
        p.put("listeners", "PLAINTEXT://localhost:" + port + ",CONTROLLER://localhost:" + controllerPort);
        p.put("advertised.listeners", "PLAINTEXT://localhost:" + port);
        p.put("controller.listener.names", "CONTROLLER");
        p.put("listener.security.protocol.map", "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT");
        p.put("inter.broker.listener.name", "PLAINTEXT");
        p.put("log.dirs", dir.resolve("logs").toString().replace('\\', '/'));
        p.put("num.partitions", "3");
        p.put("auto.create.topics.enable", "true");
        p.put("offsets.topic.replication.factor", "1");
        p.put("offsets.topic.num.partitions", "3");
        p.put("transaction.state.log.replication.factor", "1");
        p.put("transaction.state.log.min.isr", "1");
        p.put("share.coordinator.state.topic.replication.factor", "1");
        p.put("share.coordinator.state.topic.min.isr", "1");
        p.put("group.initial.rebalance.delay.ms", "0");
        return p;
    }

    public synchronized void start() {
        if (server != null) {
            return;
        }
        try {
            Path config = dir.resolve("server.properties");
            if (!Files.exists(config)) {
                StringBuilder sb = new StringBuilder();
                props().forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
                Files.writeString(config, sb.toString(), StandardCharsets.UTF_8);
                PrintStream quiet = new PrintStream(OutputStream.nullOutputStream());
                int rc = kafka.tools.StorageTool.execute(new String[]{"format", "-t", CLUSTER_ID, "-c", config.toString()}, quiet);
                if (rc != 0) {
                    throw new IllegalStateException("storage format failed: " + rc);
                }
            }
            server = new KafkaRaftServer(new KafkaConfig(props(), false), Time.SYSTEM);
            server.startup();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public synchronized void stop() {
        if (server != null) {
            server.shutdown();
            server.awaitShutdown();
            server = null;
        }
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
