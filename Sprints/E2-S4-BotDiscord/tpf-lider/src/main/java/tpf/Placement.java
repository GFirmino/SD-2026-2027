package tpf;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Rendezvous hashing ponderado pelo espaço livre. */
public final class Placement {

    public record Candidata(String id, long livre) { }

    private static final double DOIS_53 = 9007199254740992.0; // 2^53

    // Impede a criação de instâncias do seletor de réplicas.
    private Placement() { }

    // Seleciona destinos para o chunk com o peso do espaço livre definido em Wire.
    public static List<String> choose(String chunkId, long tamanho, int count, List<Candidata> vivas, Set<String> exclude) {
        return choose(chunkId, tamanho, count, vivas, exclude, Wire.ALFA);
    }

    // Filtra por espaço, ordena por pontuação decrescente e devolve até count. Determinística.
    public static List<String> choose(String chunkId, long tamanho, int count, List<Candidata> vivas,
                                      Set<String> exclude, double alfa) {
        if (count <= 0) return List.of();
        record Pontuada(String id, double pontuacao) { }
        List<Pontuada> ordenadas = new ArrayList<>();
        for (Candidata c : vivas) {
            if (exclude.contains(c.id()) || c.livre() < tamanho + Wire.MARGEM_BYTES) continue;
            ordenadas.add(new Pontuada(c.id(), pontuacao(chunkId, c.id(), c.livre(), alfa)));
        }
        ordenadas.sort(Comparator.comparingDouble(Pontuada::pontuacao).reversed().thenComparing(Pontuada::id));
        return ordenadas.stream().limit(count).map(Pontuada::id).toList();
    }

    // Calcula a pontuação de uma candidata com o valor de alfa configurado em Wire.
    static double pontuacao(String chunkId, String replicaId, long livre) {
        return pontuacao(chunkId, replicaId, livre, Wire.ALFA);
    }

    // livre^alfa / -ln(u); u vem dos primeiros 53 bits de SHA-256(chunkId|replicaId), em ]0,1[.
    static double pontuacao(String chunkId, String replicaId, long livre, double alfa) {
        double u = uniforme(chunkId, replicaId);
        return Math.pow(livre, alfa) / -Math.log(u);
    }

    // Obtém um valor determinístico entre zero e um, extremos excluídos, a partir do par chunk e réplica.
    static double uniforme(String chunkId, String replicaId) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((chunkId + "|" + replicaId).getBytes(StandardCharsets.UTF_8));
            long v = ByteBuffer.wrap(hash).getLong() >>> 11;
            return (v + 0.5) / DOIS_53;
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 indisponível.", exception);
        }
    }
}
