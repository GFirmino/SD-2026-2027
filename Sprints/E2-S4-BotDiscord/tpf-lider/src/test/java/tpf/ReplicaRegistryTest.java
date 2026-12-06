package tpf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class ReplicaRegistryTest {
    @TempDir Path directory;

    // Simula silêncio e regresso de heartbeat para verificar as transições e a exclusão de uma réplica MORTA.
    @Test
    void estadosSeguemOsHeartbeats() {
        ReplicaRegistry registry = new ReplicaRegistry(new Eventos(directory.resolve("eventos.txt")), 1.0);
        registry.onHeartbeat(new Mensagens.Heartbeat("r1", 0, 1_000_000), 0);
        registry.atualizarEstados(Wire.SUSPEITA_MS);
        assertEquals(ReplicaRegistry.EstadoReplica.SUSPEITA, registry.vistas().get(0).estado());
        registry.atualizarEstados(Wire.MORTA_MS);
        assertEquals(ReplicaRegistry.EstadoReplica.MORTA, registry.vistas().get(0).estado());
        assertTrue(registry.reserveAndChoose("a".repeat(64), 10, 1, Set.of()).isEmpty());
        registry.onHeartbeat(new Mensagens.Heartbeat("r1", 0, 1_000_000), Wire.MORTA_MS + 1);
        assertEquals(ReplicaRegistry.EstadoReplica.VIVA, registry.vistas().get(0).estado());
    }

    // Vários chunks selados ao mesmo tempo não podem ultrapassar o espaço livre da réplica.
    @Test
    void reservaAtomicaNaoUltrapassaOEspacoLivre() throws Exception {
        ReplicaRegistry registry = new ReplicaRegistry(new Eventos(directory.resolve("eventos.txt")), 1.0);
        long tamanho = 10_000;
        long quota = Wire.MARGEM_BYTES + 5 * tamanho;
        registry.onHeartbeat(new Mensagens.Heartbeat("r1", 0, quota));

        ExecutorService threads = Executors.newFixedThreadPool(8);
        List<Future<List<String>>> resultados = new ArrayList<>();
        CountDownLatch partida = new CountDownLatch(1);
        for (int i = 0; i < 40; i++) {
            String chunkId = Mensagens.sha256Hex(("c" + i).getBytes());
            resultados.add(threads.submit(() -> {
                partida.await();
                return registry.reserveAndChoose(chunkId, tamanho, 1, Set.of());
            }));
        }
        partida.countDown();
        int escolhidas = 0;
        for (Future<List<String>> r : resultados) escolhidas += r.get().size();
        threads.shutdown();

        ReplicaRegistry.Vista vista = registry.vistas().get(0);
        assertTrue(vista.usados() + vista.reservados() + Wire.MARGEM_BYTES <= quota);
        assertEquals(5, escolhidas);
    }
}
