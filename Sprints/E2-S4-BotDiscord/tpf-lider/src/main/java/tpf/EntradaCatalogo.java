package tpf;

import java.util.Arrays;
import java.util.List;

/** Linha de catalogo.txt: chunkId;lsnDe;lsnAte;tamanho;replicas;estado */
public record EntradaCatalogo(String chunkId, long lsnDe, long lsnAte, long tamanho, List<String> replicas, Estado estado) {

    public enum Estado { SELADO, DURAVEL }

    // Valida o ID, o intervalo e o tamanho e conserva uma lista imutável das réplicas.
    public EntradaCatalogo {
        if (!chunkId.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("chunkId inválido: " + chunkId);
        if (lsnDe < 1 || lsnAte < lsnDe || tamanho < 0) throw new IllegalArgumentException("Intervalo ou tamanho inválido.");
        replicas = List.copyOf(replicas);
    }

    // A entrada é imutável: devolve uma cópia com as réplicas e o estado novos.
    public EntradaCatalogo com(List<String> novasReplicas, Estado novoEstado) {
        return new EntradaCatalogo(chunkId, lsnDe, lsnAte, tamanho, novasReplicas, novoEstado);
    }

    // Converte a entrada numa linha de catalogo.txt, com os IDs das réplicas separados por vírgulas.
    public String toLinha() {
        return String.join(";", chunkId, Long.toString(lsnDe), Long.toString(lsnAte), Long.toString(tamanho),
                String.join(",", replicas), estado.name());
    }

    // Lê os seis campos guardados e reconstrói a entrada e o seu estado de durabilidade.
    public static EntradaCatalogo fromLinha(String linha) {
        String[] c = linha.split(";", -1);
        if (c.length != 6) throw new IllegalArgumentException("Linha de catálogo inválida: " + linha);
        List<String> reps = c[4].isEmpty() ? List.of() : Arrays.asList(c[4].split(","));
        return new EntradaCatalogo(c[0], Long.parseLong(c[1]), Long.parseLong(c[2]), Long.parseLong(c[3]),
                reps, Estado.valueOf(c[5]));
    }
}
