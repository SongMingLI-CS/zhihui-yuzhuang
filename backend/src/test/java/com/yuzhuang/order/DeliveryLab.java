package com.yuzhuang.order;

import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Only starts new processes in a new JUnit directory. No external URL or database is accepted. */
final class DeliveryLab implements AutoCloseable {
    private static final String HOST = "127.0.0.1";
    private static final String EXT = System.getProperty("os.name").startsWith("Windows") ? ".exe" : "";
    private final Path root;
    private final Path cluster;
    private final Path pgBin;
    private final Path redisServer;
    private Process broker;
    private LettuceConnectionFactory connectionFactory;
    private StringRedisTemplate redis;
    private DriverManagerDataSource database;

    DeliveryLab(Path directory) throws IOException {
        root = Files.createTempDirectory(directory, "services-").toRealPath();
        cluster = root.resolve("pg");
        pgBin = configuredPath("fixture.pgBin");
        redisServer = configuredPath("fixture.redisServer");
        for (Path executable : List.of(tool("initdb"), tool("pg_ctl"), redisServer)) {
            if (!Files.isRegularFile(executable) || !Files.isExecutable(executable)) {
                throw new IllegalArgumentException("Missing executable for isolated delivery test");
            }
        }
    }

    private static Path configuredPath(String name) throws IOException {
        String property = System.getProperty(name, "");
        if (property.isBlank() || !Path.of(property).isAbsolute()) {
            throw new IllegalArgumentException("Provide an absolute path for " + name);
        }
        return Path.of(property).toRealPath();
    }

    private Path tool(String name) {
        return pgBin.resolve(name + EXT);
    }

    private static int freePort() throws IOException {
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
            return socket.getLocalPort();
        }
    }

    private Process startProcess(String... args) throws IOException {
        var builder = new ProcessBuilder(args).directory(root.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.keySet().removeIf(k -> !k.equalsIgnoreCase("SystemRoot") && !k.equalsIgnoreCase("WINDIR")
                && !k.equalsIgnoreCase("SystemDrive") && !k.equalsIgnoreCase("COMSPEC"));
        for (String key : List.of("TEMP", "TMP", "TMPDIR", "HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA")) {
            env.put(key, root.toString());
        }
        env.put("PATH", pgBin + java.io.File.pathSeparator +
                (EXT.isEmpty() ? "/usr/bin:/bin" : System.getenv("SystemRoot") + "\\System32"));
        env.put("LC_ALL", "C");
        Process process = builder.start();
        process.getOutputStream().close();
        return process;
    }

    private void run(String... args) throws Exception {
        Process process = startProcess(args);
        try {
            if (!process.waitFor(75, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IllegalStateException("Fixture tool failed: " + Path.of(args[0]).getFileName());
            }
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    void start() throws Exception {
        int port = freePort();
        String proof = UUID.randomUUID().toString();
        var oneUse = root.resolve("one-use");
        Files.writeString(oneUse, proof + "\n");
        try {
            run(tool("initdb").toString(), "--no-sync", "--auth=scram-sha-256", "--pwfile", oneUse.toString(),
                    "-E", "UTF8", "--locale=C", "-U", "fixture_owner", "-D", cluster.toString());
        } finally {
            Files.deleteIfExists(oneUse);
        }
        run(tool("pg_ctl").toString(), "-w", "-t", "40", "-D", cluster.toString(), "-l",
                root.resolve("server.log").toString(), "-o", "-h " + HOST + " -p " + port +
                " -c log_min_error_statement=panic -c shared_buffers=32MB -c timezone=UTC", "start");
        database = new DriverManagerDataSource("jdbc:postgresql://" + HOST + ":" + port +
                "/postgres?sslmode=disable&connectTimeout=4&socketTimeout=15", "fixture_owner", proof);
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            try (var rs = statement.executeQuery("SELECT current_setting('data_directory'), inet_server_port()")) {
                if (!rs.next() || !Files.isSameFile(Path.of(rs.getString(1)), cluster) || rs.getInt(2) != port) {
                    throw new IllegalStateException("Refuse to initialize an unrelated cluster");
                }
            }
            var resources = new PathMatchingResourcePatternResolver();
            for (int version = 1; version <= 10; version++) {
                var matches = resources.getResources("classpath*:db/migration/V" + version + "__*.sql");
                if (matches.length != 1) throw new IllegalStateException("Missing or ambiguous migration " + version);
                try (var sql = matches[0].getInputStream()) {
                    statement.execute(new String(sql.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        }
        startRedis();
    }

    private void startRedis() throws Exception {
        int port = freePort();
        String proof = UUID.randomUUID().toString();
        Path config = root.resolve("fixture.conf");
        Files.writeString(config, "bind " + HOST + "\nport " + port + "\nprotected-mode yes\nrequirepass " + proof
                + "\nsave \"\"\nappendonly no\nmaxmemory 64mb\nloglevel warning\n");
        broker = startProcess(redisServer.toString(), config.getFileName().toString());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            if (!broker.isAlive() || System.nanoTime() >= deadline) {
                throw new IllegalStateException("Isolated broker did not start");
            }
            try (var probe = new Socket()) {
                probe.connect(new InetSocketAddress(HOST, port), 150);
                break;
            } catch (IOException starting) {
                Thread.sleep(80);
            }
        }
        var settings = new RedisStandaloneConfiguration(HOST, port);
        settings.setPassword(proof);
        connectionFactory = new LettuceConnectionFactory(settings);
        connectionFactory.afterPropertiesSet();
        try (var connection = connectionFactory.getConnection()) {
            var server = connection.serverCommands();
            var info = server.info("server");
            if (info == null || !String.valueOf(broker.pid()).equals(info.getProperty("process_id"))
                    || !Long.valueOf(0).equals(server.dbSize())) {
                throw new IllegalStateException("Refuse to use an unrelated Redis process");
            }
        }
        redis = new StringRedisTemplate(connectionFactory);
    }

    DriverManagerDataSource database() {
        return database;
    }

    StringRedisTemplate redis() {
        return redis;
    }

    @Override
    public void close() throws Exception {
        try {
            if (connectionFactory != null) connectionFactory.destroy();
        } finally {
            try {
                if (broker != null && broker.isAlive()) {
                    broker.destroy();
                    if (!broker.waitFor(10, TimeUnit.SECONDS)) broker.destroyForcibly().waitFor();
                }
            } finally {
                var pid = cluster.resolve("postmaster.pid");
                if (Files.isRegularFile(pid)) {
                    var lines = Files.readAllLines(pid);
                    if (lines.size() < 2 || !Files.isSameFile(Path.of(lines.get(1)), cluster)) {
                        throw new IllegalStateException("Unrelated data directory");
                    }
                    run(tool("pg_ctl").toString(), "-w", "-t", "30", "-D", cluster.toString(), "-m", "fast", "stop");
                }
            }
        }
    }
}
