package io.jenkins.plugins.appcircle.enterprise.app.store;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.FilePath;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Result;
import hudson.util.StreamTaskListener;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.jvnet.hudson.test.JenkinsRule;

public class EnterpriseAppStoreBuilderFailureTest {
    private static final String INVALID_EXTENSION =
            "Invalid file extension: app.txt. For Android, use .apk or .aab. For iOS, use .ipa.";

    @Rule
    public JenkinsRule j = new JenkinsRule();

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final AtomicInteger publishStatus = new AtomicInteger(400);
    private final Map<String, String> bodies = new ConcurrentHashMap<>();
    private final AtomicInteger publishCalls = new AtomicInteger();
    private final AtomicReference<Thread> interruptAfterTaskStatus = new AtomicReference<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private HttpServer server;
    private ExecutorService executor;
    private String baseUrl;

    @Before
    public void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        bodies.put("POST /auth/v2/token", "{\"access_token\":\"test-token\"}");
        bodies.put(
                "GET /store/v1/profiles/app-versions",
                "{\"fileId\":\"file-1\",\"uploadUrl\":\"" + baseUrl
                        + "/upload\",\"configuration\":{\"httpMethod\":\"PUT\"}}");
        bodies.put("PUT /upload", "");
        bodies.put("POST /store/v1/profiles/app-versions", "{\"taskId\":\"task-1\"}");
        bodies.put("GET /task/v1/tasks/task-1", "{\"taskId\":\"task-1\",\"stateValue\":3,\"stateName\":\"Completed\"}");
        bodies.put(
                "GET /store/v2/profiles",
                "[{\"id\":\"profile-1\",\"name\":\"App\",\"lastBinaryReceivedDate\":\"2026-01-01T00:00:00Z\"}]");
        bodies.put(
                "GET /store/v2/profiles/profile-1/app-versions",
                "[{\"id\":\"version-1\",\"updateDate\":\"2026-01-01T00:00:00Z\"}]");
    }

    @After
    public void stopServer() {
        server.stop(0);
        executor.shutdownNow();
        scheduler.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            in.readAllBytes();
        }
        String key =
                exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
        int status = 200;
        String body;
        if (key.equals("PATCH /store/v2/profiles/profile-1/app-versions/version-1")) {
            publishCalls.incrementAndGet();
            status = publishStatus.get();
            body = status == 200 ? "{}" : "{\"message\":\"rejected\"}";
        } else if (bodies.containsKey(key)) {
            body = bodies.get(key);
        } else {
            status = 404;
            body = "{}";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
        exchange.close();
        if (key.equals("GET /task/v1/tasks/task-1")) {
            Thread target = interruptAfterTaskStatus.getAndSet(null);
            if (target != null) {
                scheduler.schedule(target::interrupt, 500, TimeUnit.MILLISECONDS);
            }
        }
    }

    private EnterpriseAppStoreBuilder serverBuilder(String publishType) {
        EnterpriseAppStoreBuilder builder =
                new EnterpriseAppStoreBuilder("test-pat", "app.ipa", "Release notes", "Summary", publishType);
        builder.setAuthEndpoint(baseUrl);
        builder.setApiEndpoint(baseUrl);
        return builder;
    }

    private FilePath workspace() throws Exception {
        FilePath workspace = new FilePath(tmp.newFolder());
        workspace.child("app.ipa").write("binary", "UTF-8");
        workspace.child("app.apk").write("binary", "UTF-8");
        return workspace;
    }

    private String perform(EnterpriseAppStoreBuilder builder) throws Exception {
        return perform(builder, j.buildAndAssertSuccess(j.createFreeStyleProject()), workspace());
    }

    private String perform(EnterpriseAppStoreBuilder builder, FreeStyleBuild run, FilePath workspace) throws Exception {
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        builder.perform(
                run,
                workspace,
                new EnvVars(),
                j.createLocalLauncher(),
                new StreamTaskListener(log, StandardCharsets.UTF_8));
        return log.toString(StandardCharsets.UTF_8);
    }

    @Test
    public void invalidExtensionThrowsAbortException() {
        EnterpriseAppStoreBuilder builder =
                new EnterpriseAppStoreBuilder("test-pat", "app.txt", "Release notes", "Summary", "0");
        AbortException error = assertThrows(AbortException.class, () -> perform(builder));
        assertEquals(INVALID_EXTENSION, error.getMessage());
    }

    @Test
    public void freestyleBuildFailsWithTheErrorLine() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        project.getBuildersList()
                .add(new EnterpriseAppStoreBuilder("test-pat", "app.txt", "Release notes", "Summary", "0"));
        FreeStyleBuild build = j.buildAndAssertStatus(Result.FAILURE, project);
        j.assertLogContains("ERROR: " + INVALID_EXTENSION, build);
    }

    @Test(timeout = 60_000)
    public void invalidUriAbortsAndAnInterruptStaysAnInterrupt() throws Exception {
        FreeStyleBuild run = j.buildAndAssertSuccess(j.createFreeStyleProject());
        FilePath workspace = workspace();

        EnterpriseAppStoreBuilder badUri =
                new EnterpriseAppStoreBuilder("test-pat", "app.apk", "Release notes", "Summary", "0");
        badUri.setAuthEndpoint("http://bad host");
        badUri.setApiEndpoint("http://bad host");
        AbortException error = assertThrows(AbortException.class, () -> perform(badUri, run, workspace));
        assertTrue(error.getMessage(), error.getMessage().startsWith("Invalid URI:"));
        assertTrue(error.getMessage(), error.getMessage().contains("http://bad host/auth/v2/token"));

        EnterpriseAppStoreBuilder unreachable =
                new EnterpriseAppStoreBuilder("test-pat", "app.apk", "Release notes", "Summary", "0");
        unreachable.setAuthEndpoint("http://127.0.0.1:1");
        unreachable.setApiEndpoint("http://127.0.0.1:1");
        try {
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, () -> perform(unreachable, run, workspace));
        } finally {
            Thread.interrupted();
        }
    }

    @Test(timeout = 60_000)
    public void rejectedPublishThrowsAbortException() {
        AbortException error = assertThrows(AbortException.class, () -> perform(serverBuilder("1")));
        assertEquals("The app could not be published.", error.getMessage());
        assertEquals(1, publishCalls.get());
    }

    @Test(timeout = 60_000)
    public void unreadableProfileListThrowsAbortException() {
        bodies.put("GET /store/v2/profiles", "not json");
        AbortException error = assertThrows(AbortException.class, () -> perform(serverBuilder("1")));
        assertTrue(error.getMessage(), error.getMessage().contains("JSONArray"));
        assertEquals(0, publishCalls.get());
    }

    @Test(timeout = 60_000)
    public void acceptedPublishPasses() throws Exception {
        publishStatus.set(200);
        String log = perform(serverBuilder("1"));
        assertTrue(log, log.contains("app.ipa uploaded to the Appcircle Enterprise Store successfully."));
        assertTrue(log, log.contains("App is published."));
        assertEquals(1, publishCalls.get());
    }

    @Test(timeout = 60_000)
    public void canceledUploadAbortsAndAnInterruptDuringPollingStaysAnInterrupt() throws Exception {
        FreeStyleBuild run = j.buildAndAssertSuccess(j.createFreeStyleProject());
        FilePath workspace = workspace();

        bodies.put("GET /task/v1/tasks/task-1", "{\"taskId\":\"task-1\",\"stateValue\":2,\"stateName\":\"Canceled\"}");
        AbortException canceled = assertThrows(AbortException.class, () -> perform(serverBuilder("0"), run, workspace));
        assertEquals("task-1 id upload request failed with status Canceled", canceled.getMessage());

        bodies.put("GET /task/v1/tasks/task-1", "{\"taskId\":\"task-1\",\"stateValue\":1,\"stateName\":\"Begin\"}");
        interruptAfterTaskStatus.set(Thread.currentThread());
        try {
            assertThrows(InterruptedException.class, () -> perform(serverBuilder("0"), run, workspace));
        } finally {
            Thread.interrupted();
        }
        assertNull(interruptAfterTaskStatus.get());
        assertEquals(0, publishCalls.get());
    }
}
