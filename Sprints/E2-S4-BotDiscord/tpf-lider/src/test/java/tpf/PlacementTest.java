package tpf;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PlacementTest {
    private static final long MB = 1024 * 1024;
    private static final List<Placement.Candidata> QUATRO = List.of(
            new Placement.Candidata("r8", 8 * MB), new Placement.Candidata("r2", 2 * MB),
            new Placement.Candidata("r4", 4 * MB), new Placement.Candidata("r6", 6 * MB));

    // Confirma que os mesmos parâmetros devolvem a mesma escolha de réplicas.
    @Test
    void escolhaDeterministica() {
        String chunkId = "a".repeat(64);
        assertEquals(Placement.choose(chunkId, 4096, 3, QUATRO, Set.of(), 1.0),
                Placement.choose(chunkId, 4096, 3, QUATRO, Set.of(), 1.0));
    }

    // Confirma a exclusão de IDs, o filtro de espaço livre e a ausência de destinos repetidos.
    @Test
    void respeitaExclusaoEspacoEContagem() {
        String chunkId = "b".repeat(64);
        List<Placement.Candidata> comCheia = new ArrayList<>(QUATRO);
        comCheia.add(new Placement.Candidata("cheia", Wire.MARGEM_BYTES + 100));
        List<String> escolhidas = Placement.choose(chunkId, 4096, 5, comCheia, Set.of("r8"), 1.0);
        assertEquals(3, escolhidas.size());
        assertFalse(escolhidas.contains("r8"));
        assertFalse(escolhidas.contains("cheia"));
        assertEquals(new HashSet<>(escolhidas).size(), escolhidas.size());
    }

    // Verifica que a transformação do hash produz valores estritamente entre zero e um.
    @Test
    void uniformeFicaEmIntervaloAberto() {
        for (int i = 0; i < 1000; i++) {
            double u = Placement.uniforme("chunk" + i, "r" + i);
            assertTrue(u > 0 && u < 1);
        }
    }

    // Experiência 5: fração de chunks em que cada réplica é a primeira escolha.
    @Test
    void distribuicaoDaPrimeiraEscolha() {
        Map<String, Double> alfa1 = primeiras(1.0);
        System.out.println("alfa=0 " + primeiras(0.0));
        System.out.println("alfa=1 " + alfa1);
        System.out.println("alfa=2 " + primeiras(2.0));
        assertEquals(0.40, alfa1.get("r8"), 0.03);
        assertEquals(0.10, alfa1.get("r2"), 0.03);
    }

    // Mede em 10 000 chunks a fração de primeiras escolhas por réplica para o alfa indicado.
    private static Map<String, Double> primeiras(double alfa) {
        int n = 10_000;
        Map<String, Integer> contagem = new TreeMap<>();
        for (int i = 0; i < n; i++) {
            String chunkId = Mensagens.sha256Hex(("chunk-" + i).getBytes());
            contagem.merge(Placement.choose(chunkId, 4096, 1, QUATRO, Set.of(), alfa).get(0), 1, Integer::sum);
        }
        Map<String, Double> fracoes = new TreeMap<>();
        contagem.forEach((id, c) -> fracoes.put(id, Math.round(1000.0 * c / n) / 1000.0));
        return fracoes;
    }
}
