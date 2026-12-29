package tech.kayys.gamelan.dispatcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Exercises ownership verification and completion against Redis, including
 * stale-context rejection and atomic cleanup of all per-task indexes.
 */
@Testcontainers(disabledWithoutDocker = true)
class RedisGrpcTaskStreamLifecycleIntegrationTest {

    private static final String EXECUTOR = "executor/a";
    private static final String TASK_ID = "workflow-1:node-2:1";
    private static final String LEASE_ID = "lease-42";
    private static final String TOKEN = "9223372036854775807";
    private static final String GROUP = "gamelan-grpc-stream";
    private static final String CONSUMER = "executor-a-test";
    private static final long ACKNOWLEDGED_AT = 1_700_000_000_000L;

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);

    private RedisGrpcTaskStreamKeyspace keyspace;
    private DispatchContext context;

    @BeforeEach
    void preparePendingAssignment() throws Exception {
        redis("FLUSHDB");
        keyspace = RedisGrpcTaskStreamKeyspace.forTask(
                TASK_ID, EXECUTOR, RedisGrpcTaskStreamKeyspace.DEFAULT_PARTITION_COUNT);
        context = new DispatchContext(LEASE_ID, Long.MAX_VALUE);
        redis("XGROUP", "CREATE", keyspace.streamKey(), GROUP, "0", "MKSTREAM");
        redis(
                "EVAL",
                RedisGrpcTaskStreamScripts.assignScript(),
                "4",
                keyspace.streamKey(),
                keyspace.ownerKey(),
                keyspace.messageKey(),
                keyspace.assignmentKey(),
                "payload",
                EXECUTOR,
                LEASE_ID,
                TOKEN,
                TASK_ID);
        redis("XREADGROUP", "GROUP", GROUP, CONSUMER, "COUNT", "1", "STREAMS", keyspace.streamKey(), ">");
        redis(
                "EVAL",
                RedisGrpcTaskStreamScripts.acknowledgeScript(),
                "3",
                keyspace.ownerKey(),
                keyspace.assignmentKey(),
                keyspace.inFlightKey(),
                EXECUTOR,
                LEASE_ID,
                TOKEN,
                Long.toString(ACKNOWLEDGED_AT),
                TASK_ID);
    }

    @Test
    void verifyAcceptsExactOwnerLeaseAndFencingToken() throws Exception {
        assertEquals("1", redisEval(RedisGrpcTaskStreamScripts.verifyCommand(
                keyspace, EXECUTOR, context)).trim());
    }

    @Test
    void verifyRejectsStaleTokenAndDifferentExecutor() throws Exception {
        String stale = redisEval(RedisGrpcTaskStreamScripts.verifyCommand(
                keyspace, EXECUTOR, new DispatchContext(LEASE_ID, Long.MAX_VALUE - 1)));
        String wrongExecutor = redisEval(RedisGrpcTaskStreamScripts.verifyCommand(
                keyspace, "other-executor", context));

        assertTrue(stale.contains("assignment context mismatch"), stale);
        assertTrue(wrongExecutor.contains("owner mismatch"), wrongExecutor);
        assertEquals(EXECUTOR, redis("GET", keyspace.ownerKey()).trim());
        assertEquals(TOKEN, redis("HGET", keyspace.assignmentKey(), "fencingToken").trim());
        assertEquals("1", redis("XPENDING", keyspace.streamKey(), GROUP).split("\\n")[0]);
    }

    @Test
    void completionAcknowledgesAndCleansAllOwnershipIndexesAtomically() throws Exception {
        String result = redisEval(RedisGrpcTaskStreamScripts.completeCommand(
                keyspace, GROUP, EXECUTOR, context, TASK_ID));

        assertEquals("1", result.split("\\n")[0]);
        assertEquals("1", result.split("\\n")[1]);
        assertEquals("", redis("GET", keyspace.ownerKey()).trim());
        assertEquals("", redis("GET", keyspace.messageKey()).trim());
        assertEquals("0", redis("EXISTS", keyspace.assignmentKey()).trim());
        assertEquals("", redis("ZSCORE", keyspace.inFlightKey(), TASK_ID).trim());
        assertEquals("0", redis("XPENDING", keyspace.streamKey(), GROUP).split("\\n")[0]);
    }

    @Test
    void staleCompletionLeavesPendingEntryAndOwnershipIndexesUntouched() throws Exception {
        String result = redisEval(RedisGrpcTaskStreamScripts.completeCommand(
                keyspace, GROUP, EXECUTOR,
                new DispatchContext(LEASE_ID, Long.MAX_VALUE - 1), TASK_ID));

        assertTrue(result.contains("assignment context mismatch"), result);
        assertEquals(EXECUTOR, redis("GET", keyspace.ownerKey()).trim());
        assertEquals(TOKEN, redis("HGET", keyspace.assignmentKey(), "fencingToken").trim());
        assertEquals("1", redis("XPENDING", keyspace.streamKey(), GROUP).split("\\n")[0]);
        assertEquals(Double.toString((double) ACKNOWLEDGED_AT),
                redis("ZSCORE", keyspace.inFlightKey(), TASK_ID).trim());
    }

    @Test
    void completionRejectsAnotherExecutorWithoutCleaningOwnership() throws Exception {
        String result = redisEval(RedisGrpcTaskStreamScripts.completeCommand(
                keyspace, GROUP, "other-executor", context, TASK_ID));

        assertTrue(result.contains("owner mismatch"), result);
        assertEquals(EXECUTOR, redis("GET", keyspace.ownerKey()).trim());
        assertEquals("1", redis("XPENDING", keyspace.streamKey(), GROUP).split("\\n")[0]);
    }

    private static String redisEval(java.util.List<String> evalArgs) throws IOException, InterruptedException {
        String[] command = new String[evalArgs.size() + 1];
        command[0] = "EVAL";
        for (int i = 0; i < evalArgs.size(); i++) {
            command[i + 1] = evalArgs.get(i);
        }
        return redis(command);
    }

    private static String redis(String... args) throws IOException, InterruptedException {
        String[] safeArgs = args;
        // redis-cli parses a script beginning with '--' as a CLI option unless
        // it starts with a non-option character.
        if (args.length > 0 && args[0].startsWith("--")) {
            safeArgs = args.clone();
            safeArgs[0] = "local _gamelan_cli_script_prefix = true\n" + safeArgs[0];
        }
        String[] command = new String[safeArgs.length + 2];
        command[0] = "redis-cli";
        command[1] = "--raw";
        System.arraycopy(safeArgs, 0, command, 2, safeArgs.length);
        var result = REDIS.execInContainer(command);
        assertEquals(0, result.getExitCode(), result.getStderr());
        return result.getStdout();
    }
}
