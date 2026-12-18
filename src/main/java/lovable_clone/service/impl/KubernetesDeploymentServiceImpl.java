package lovable_clone.service.impl;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ExecListener;
import io.fabric8.kubernetes.client.dsl.ExecWatch;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import lovable_clone.dto.deploy.DeployResponse;
import lovable_clone.service.DeploymentService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
@Slf4j
public class KubernetesDeploymentServiceImpl implements DeploymentService {
    private final KubernetesClient client;
    private final StringRedisTemplate redisTemplate;

    private static final String NAMESPACE = "lovable";
    private static final String POOL_LABEL = "status";
    private static final String PROJECT_LABEL = "project-id";
    private static final String IDLE = "idle";
    private static final String BUSY = "busy";
    private static final String SYNCER_CONTAINER = "syncer";
    private static final String RUNNER_CONTAINER = "runner";
    private static final String REVERSE_PROXY_PORT = "8090";

    // Base domain for preview URLs (project-<id>.<domain>). Use "localhost" for local dev:
    // browsers resolve *.localhost to 127.0.0.1 without any DNS / hosts setup.
    @Value("${preview.domain:app.domain.com}")
    private String previewDomain;
    @Override
    public DeployResponse deploy(Long projectId) {
        String domain = "project-" + projectId + "." + previewDomain;

        Pod existingPod = findActivePod(projectId);

        if(existingPod != null) {
            // Make sure the dependency watcher runs (no-op if it already does). Pods claimed before the
            // watcher existed get one here, which also installs any packages added since the first deploy.
            ensureRunnerScript(existingPod.getMetadata().getName(), "watch");
            registerRoute(domain, existingPod);
            return new DeployResponse("http://"+domain+":"+REVERSE_PROXY_PORT);
        }

        return claimAndStartNewPod(projectId, domain);
    }
    private DeployResponse claimAndStartNewPod(Long projectId, String domain) {
        Pod pod = client.pods().inNamespace(NAMESPACE)
                .withLabel(POOL_LABEL, IDLE)
                .list().getItems().stream()
                // Only claim pods that are actually up; a Pending pod can't be exec'd into
                .filter(p -> "Running".equals(p.getStatus().getPhase()) && p.getStatus().getPodIP() != null)
                .findFirst()
                .orElseThrow(() -> new RuntimeException("No idle runners available. Please scale up the runner-pool."));

        String podName = pod.getMetadata().getName();
        log.info("Claiming pod {} for project {}", podName, projectId);

        client.pods().inNamespace(NAMESPACE).withName(podName).edit(p -> {
            p.getMetadata().getLabels().put(POOL_LABEL, BUSY);
            p.getMetadata().getLabels().put(PROJECT_LABEL, projectId.toString());
            return p;
        });

        try {
            // Syncer Commands
            String initialSyncCmd = String.format(
                    "mc mirror --overwrite myminio/projects/%d/ /app/",
                    projectId);

            log.info("Starting initial sync for project {} in pod {}", projectId, podName);
            execCommand(podName, SYNCER_CONTAINER, "sh", "-c", initialSyncCmd);

            String watchCmd = String.format(
                    "nohup mc mirror --overwrite --watch myminio/projects/%d/ /app/ > /app/sync.log 2>&1 &",
                    projectId);
            execCommand(podName, SYNCER_CONTAINER, "sh", "-c", watchCmd);

            // Runner: npm install, start the dev server, then keep re-installing whenever package.json changes
            log.info("Starting dev server for project {}...", projectId);
            ensureRunnerScript(podName, "start");

            registerRoute(domain, pod);

            log.info("Deployment successful: http://{}:{}", domain, REVERSE_PROXY_PORT);
            return new DeployResponse("http://" + domain + ":" + REVERSE_PROXY_PORT);

        } catch(Exception e) {
            log.error("Deployment failed for project {}. Releasing pod {}.", projectId, podName, e);
            client.pods().inNamespace(NAMESPACE).withName(podName).delete();
            throw new RuntimeException("Failed to deploy the project with id: "+projectId);
        }
    }
    /**
     * Runner supervisor script, executed in the runner container.
     *  mode "start": npm install, start Vite, then watch package.json
     *  mode "watch": npm install once (catch up), then watch package.json (dev server already running)
     * The AI often adds dependencies after the preview is up; without the watcher those imports fail.
     */
    private static final String RUNNER_SCRIPT = """
            #!/bin/sh
            cd /app
            if [ -f /tmp/runner.pid ] && kill -0 "$(cat /tmp/runner.pid)" 2>/dev/null; then exit 0; fi
            echo $$ > /tmp/runner.pid
            pkg_hash() { md5sum package.json 2>/dev/null | cut -d' ' -f1; }
            dev_up() {
              { [ -f /tmp/dev.pid ] && kill -0 "$(cat /tmp/dev.pid)" 2>/dev/null; } \\
                || wget -q -T 2 -O /dev/null http://127.0.0.1:5173 2>/dev/null
            }
            start_dev() {
              nohup npm run dev -- --host 0.0.0.0 --port 5173 > /app/dev.log 2>&1 &
              echo $! > /tmp/dev.pid
            }
            npm install
            last=$(pkg_hash)
            dev_up || start_dev
            while true; do
              sleep 3
              # Self-heal: the dev server dies with the container (node/cluster restart) while this
              # supervisor may be re-launched in "watch" mode, so always make sure Vite is serving.
              dev_up || { echo "[runner] dev server down - restarting"; start_dev; }
              cur=$(pkg_hash)
              if [ -n "$cur" ] && [ "$cur" != "$last" ]; then
                last=$cur
                echo "[runner] package.json changed - running npm install"
                npm install || echo "[runner] npm install failed"
              fi
            done
            """;

    private void ensureRunnerScript(String podName, String mode) {
        String b64 = java.util.Base64.getEncoder()
                .encodeToString(RUNNER_SCRIPT.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String cmd = "echo " + b64 + " | base64 -d > /tmp/runner.sh && nohup sh /tmp/runner.sh " + mode
                + " > /tmp/runner.log 2>&1 &";
        execCommand(podName, RUNNER_CONTAINER, "sh", "-c", cmd);
    }

    private void registerRoute(String domain, Pod pod) {
        String podIp = pod.getStatus().getPodIP();
        if (podIp == null) throw new RuntimeException("Pod is running but has no IP!");

        redisTemplate.opsForValue().set("route:" + domain, podIp + ":5173", 6, TimeUnit.HOURS);
    }

    private void execCommand(String podName, String container, String... command) {
        log.debug("Exec in {}:{} -> {}", podName, container, String.join(" ", command));

        CompletableFuture<String> data = new CompletableFuture<>();
        try (ExecWatch ignored = client.pods().inNamespace(NAMESPACE).withName(podName)
                .inContainer(container)
                .writingOutput(new ByteArrayOutputStream())
                .writingError(new ByteArrayOutputStream())
                .usingListener(new ExecListener() {
                    @Override
                    public void onClose(int code, String reason) {
                        data.complete("Done");
                    }
                })
                .exec(command)) {

            // Wait briefly to ensure command fired (Fabric8 exec is async)
            // For long running background jobs (nohup), we don't wait for "Done"
            if (command[command.length - 1].trim().endsWith("&")) {
                Thread.sleep(500);
            } else {
                data.get(30, TimeUnit.SECONDS); // Block for synchronous setup commands (npm install)
            }

        } catch (Exception e) {
            log.error("Exec failed", e);
            throw new RuntimeException("Pod Execution Failed", e);
        }
    }
    Pod findActivePod(Long projectId) {
        return client.pods().inNamespace(NAMESPACE)
                .withLabel(PROJECT_LABEL, projectId.toString())
                .withLabel(POOL_LABEL, BUSY) // Only find active/busy ones
                .list().getItems().stream()
                .filter(pod -> pod.getStatus().getPhase().equals("Running"))
                .findFirst()
                .orElse(null);
    }
}
