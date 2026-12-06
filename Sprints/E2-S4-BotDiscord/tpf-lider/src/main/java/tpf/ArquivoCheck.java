package tpf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Analisa apenas os ficheiros deixados por uma execução. */
public final class ArquivoCheck {
    private record Evento(long instante, String nome, String detalhe) { }
    private record Selagem(long de, long ate, boolean duravel) { }
    private record Replica(String id, Path pasta, Path log, Set<String> chunks, long bytes, long quota) { }

    // Impede instanciar esta ferramenta de linha de comando.
    private ArquivoCheck() { }

    // DEFESA · Onde se correm as seis verificações da ficha?
    // Recebe a pasta do líder, uma ou mais pastas de réplicas e um falhas.txt opcional.
    public static void main(String[] args) throws IOException {
        if (args.length < 2) {
            System.err.println("Uso: ArquivoCheck <pastaLider> <pastaReplica>... [falhas.txt]");
            System.exit(2);
        }
        Path lider = Path.of(args[0]);
        if (Files.isDirectory(lider.resolve("dados-lider"))) lider = lider.resolve("dados-lider");
        Path ultimo = Path.of(args[args.length - 1]);
        Path falhas = Files.isRegularFile(ultimo) ? ultimo : null;
        List<Replica> replicas = new ArrayList<>();
        for (int i = 1; i < args.length - (falhas == null ? 0 : 1); i++) {
            carregarReplicas(Path.of(args[i]), replicas);
        }
        if (replicas.isEmpty()) throw new IOException("Nenhuma pasta dados-<id> encontrada");
        System.out.print(relatorio(lider, replicas, falhas));
    }

    // Reúne as secções e usa a última configuração de R que foi registada.
    private static String relatorio(Path lider, List<Replica> replicas, Path falhas) throws IOException {
        List<Evento> eventos = lerEventos(lider.resolve("eventos-lider.txt"));
        List<Registo> finalizados = lerDiario(lider.resolve("registos.log"));
        List<EntradaCatalogo> catalogo = Catalog.deManifesto(Files.readAllBytes(lider.resolve("catalogo.txt")));
        int r = eventos.stream().filter(e -> e.nome().equals("CONFIG_R"))
                .mapToInt(e -> Integer.parseInt(e.detalhe())).reduce((a, b) -> b).orElse(Wire.R);
        StringBuilder texto = new StringBuilder();
        durabilidade(texto, lider, finalizados);
        replicacao(texto, catalogo, replicas, r);
        ocupacao(texto, replicas);
        reparacoes(texto, eventos, falhas);
        zeroKnowledge(texto, replicas, finalizados, lider.resolve("registos-referencia.log"));
        integridade(texto, eventos);
        return texto.toString();
    }

    // Aceita a própria pasta de dados ou a pasta de trabalho que contém uma ou mais réplicas.
    private static void carregarReplicas(Path pasta, List<Replica> destino) throws IOException {
        if (!Files.isDirectory(pasta)) throw new IOException("Pasta inexistente: " + pasta);
        if (pasta.getFileName().toString().startsWith("dados-")) {
            destino.add(lerReplica(pasta));
            return;
        }
        try (var conteudo = Files.list(pasta)) {
            for (Path dados : conteudo.filter(Files::isDirectory).filter(p -> p.getFileName().toString().startsWith("dados-"))
                    .sorted().toList()) {
                destino.add(lerReplica(dados));
            }
        }
    }

    // Mede os binários e identifica os pares completos em disco.
    private static Replica lerReplica(Path pasta) throws IOException {
        String id = pasta.getFileName().toString().substring("dados-".length());
        Set<String> chunks = new TreeSet<>();
        long bytes = 0;
        try (var ficheiros = Files.list(pasta)) {
            for (Path ficheiro : ficheiros.filter(Files::isRegularFile).toList()) {
                String nome = ficheiro.getFileName().toString();
                if (nome.matches("[0-9a-f]{64}\\.bin")) {
                    bytes += Files.size(ficheiro);
                    String chunk = nome.substring(0, 64);
                    if (Files.isRegularFile(pasta.resolve(chunk + ".hdr"))) chunks.add(chunk);
                }
            }
        }
        Path quota = pasta.resolve("quota.txt");
        long limite = Files.exists(quota) ? Long.parseLong(Files.readString(quota).strip()) : -1;
        return new Replica(id, pasta, pasta.resolveSibling("eventos-" + id + ".txt"), Set.copyOf(chunks), bytes, limite);
    }

    // Distingue perdas de registos sem selagem, selados sem ACK suficientes e já duráveis.
    private static void durabilidade(StringBuilder texto, Path lider, List<Registo> finalizados) throws IOException {
        texto.append("=== Durabilidade ===\n");
        Path referencia = lider.resolve("registos-referencia.log");
        if (!Files.isRegularFile(referencia)) {
            texto.append("Sem registos-referencia.log para comparar perdas.\n");
            return;
        }
        Path eventos = lider.resolve("eventos-referencia.txt");
        if (!Files.isRegularFile(eventos)) {
            texto.append("Sem eventos-referencia.txt para distinguir os estados antes da falha.\n");
            return;
        }

        Set<Long> presentes = finalizados.stream().map(Registo::lsn).collect(Collectors.toSet());
        List<Evento> origem = lerEventos(eventos);
        Set<String> duraveis = origem.stream().filter(e -> e.nome().equals("DURAVEL"))
                .map(Evento::detalhe).collect(Collectors.toSet());
        List<Selagem> selagens = new ArrayList<>();
        for (Evento evento : origem) {
            if (!evento.nome().equals("SELADO")) continue;
            Map<String, String> campos = Arrays.stream(evento.detalhe().split(";"))
                    .filter(c -> c.contains("="))
                    .map(c -> c.split("=", 2)).collect(Collectors.toMap(c -> c[0], c -> c[1], (a, b) -> b));
            selagens.add(new Selagem(Long.parseLong(campos.get("de")), Long.parseLong(campos.get("ate")),
                    duraveis.contains(campos.get("chunkId"))));
        }

        List<Long> nunca = new ArrayList<>(), semAck = new ArrayList<>(), perdasDuraveis = new ArrayList<>();
        for (Registo registo : lerDiario(referencia)) {
            long lsn = registo.lsn();
            if (presentes.contains(lsn)) continue;
            Selagem selagem = selagens.stream().filter(s -> s.de() <= lsn && lsn <= s.ate()).findFirst().orElse(null);
            if (selagem == null) nunca.add(lsn);
            else if (selagem.duravel()) perdasDuraveis.add(lsn);
            else semAck.add(lsn);
        }
        texto.append("Nunca selados: ").append(nunca.size()).append(' ').append(nunca).append('\n')
                .append("Selados sem DURAVEL: ").append(semAck.size()).append(' ').append(semAck).append('\n')
                .append("Registos duráveis perdidos: ").append(perdasDuraveis.size()).append(' ').append(perdasDuraveis).append('\n');
    }

    // Compara cópias em disco e catálogo, incluindo chunks desconhecidos do líder.
    private static void replicacao(StringBuilder texto, List<EntradaCatalogo> catalogo, List<Replica> replicas, int r) {
        texto.append("\n=== Replicação final ===\n");
        Map<String, Set<String>> real = new TreeMap<>();
        Map<String, List<String>> esperado = new TreeMap<>();
        for (EntradaCatalogo entrada : catalogo) esperado.put(entrada.chunkId(), entrada.replicas());
        for (Replica replica : replicas) {
            for (String id : replica.chunks()) real.computeIfAbsent(id, chave -> new TreeSet<>()).add(replica.id());
        }
        Set<String> todos = new TreeSet<>(esperado.keySet());
        todos.addAll(real.keySet());
        int menos = 0, iguais = 0, mais = 0;
        for (String id : todos) {
            Set<String> emDisco = real.getOrDefault(id, Set.of());
            texto.append(id).append(" disco=").append(emDisco).append(" catálogo=")
                    .append(esperado.containsKey(id) ? esperado.get(id) : "desconhecido").append('\n');
            if (emDisco.size() < r) menos++;
            else if (emDisco.size() == r) iguais++;
            else mais++;
        }
        texto.append("R=").append(r).append(" · < R: ").append(menos).append(" · = R: ").append(iguais)
                .append(" · > R: ").append(mais).append('\n');
    }

    // Calcula percentagens, desvio-padrão e recusas por quota mesmo quando o limite físico foi respeitado.
    private static void ocupacao(StringBuilder texto, List<Replica> replicas) throws IOException {
        texto.append("\n=== Ocupação ===\n");
        List<Double> percentagens = new ArrayList<>();
        for (Replica replica : replicas) {
            texto.append(replica.id()).append(" bytes=").append(replica.bytes()).append(" quota=").append(replica.quota());
            if (replica.quota() > 0) {
                double percentagem = 100.0 * replica.bytes() / replica.quota();
                percentagens.add(percentagem);
                texto.append(String.format(java.util.Locale.ROOT, " ocupação=%.2f%%", percentagem));
                if (replica.bytes() > replica.quota()) texto.append(" QUOTA ULTRAPASSADA");
            }
            long recusas = lerEventos(replica.log()).stream().filter(e -> e.nome().equals("QUOTA")).count();
            texto.append(" STORE recusados por quota=").append(recusas).append('\n');
        }
        if (percentagens.isEmpty()) return;
        double media = percentagens.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
        double desvio = Math.sqrt(percentagens.stream().mapToDouble(p -> Math.pow(p - media, 2)).average().orElseThrow());
        texto.append(String.format(java.util.Locale.ROOT, "Desvio-padrão: %.4f pontos percentuais%n", desvio));
    }

    // Associa transições de estado, envios e ACK pelo intervalo da falha e pelo par chunk/destino.
    private static void reparacoes(StringBuilder texto, List<Evento> eventos, Path falhas) throws IOException {
        texto.append("\n=== Reparações ===\n");
        if (falhas == null) {
            texto.append("Sem falhas.txt para cruzar com os eventos.\n");
            return;
        }
        Map<Evento, String> incidentes = new LinkedHashMap<>();
        for (String linha : Files.readAllLines(falhas)) {
            if (linha.isBlank()) continue;
            String[] c = linha.split(";", -1);
            if (c.length != 2) throw new IOException("Linha inválida em falhas.txt");
            long inicio = c[1].matches("\\d+") ? Long.parseLong(c[1]) : Instant.parse(c[1]).toEpochMilli();
            incidentes.put(new Evento(inicio, "FALHA", c[0]), c[0]);
        }
        var ordem = incidentes.keySet().stream().sorted(Comparator.comparingLong(Evento::instante)).toList();
        for (int i = 0; i < ordem.size(); i++) {
            Evento falha = ordem.get(i);
            long fim = i + 1 < ordem.size() ? ordem.get(i + 1).instante() : Long.MAX_VALUE;
            long morta = eventos.stream().filter(e -> e.instante() >= falha.instante() && e.instante() < fim
                            && e.nome().equals("ESTADO") && e.detalhe().startsWith(falha.detalhe() + " ")
                            && e.detalhe().endsWith(" -> MORTA"))
                    .mapToLong(Evento::instante).findFirst().orElse(-1);
            Map<String, Long> pedidos = new LinkedHashMap<>();
            Set<String> reparados = new LinkedHashSet<>();
            long primeiro = -1;
            long ultimoAck = -1;
            for (Evento evento : eventos) {
                if (morta < 0 || evento.instante() < morta || evento.instante() >= fim) continue;
                if (evento.nome().equals("REGRESSO") && evento.detalhe().equals(falha.detalhe())) break;
                String[] c = evento.detalhe().split(";", -1);
                if (evento.nome().equals("REPARACAO") && c.length >= 3) {
                    if (primeiro < 0) primeiro = evento.instante();
                    pedidos.put(c[0] + ";" + c[2], evento.instante());
                } else if (evento.nome().equals("ACK") && c.length >= 2 && pedidos.remove(c[0] + ";" + c[1]) != null) {
                    ultimoAck = evento.instante();
                    reparados.add(c[0]);
                }
            }
            texto.append(falha.detalhe()).append(" falha=").append(falha.instante()).append(" MORTA=").append(morta)
                    .append(" primeiro REPARACAO=").append(primeiro).append(" último ACK=").append(ultimoAck)
                    .append(" chunks reparados=").append(reparados.size()).append('\n');
        }
    }

    // Procura textos completos de mais de oito caracteres, do diário final e da referência.
    private static void zeroKnowledge(StringBuilder texto, List<Replica> replicas, List<Registo> registos,
                                      Path referencia) throws IOException {
        texto.append("\n=== Zero-knowledge ===\n");
        Set<String> frases = new LinkedHashSet<>();
        for (Registo item : registos) if (item.texto().codePointCount(0, item.texto().length()) > 8) frases.add(item.texto());
        for (Registo item : lerDiario(referencia)) if (item.texto().codePointCount(0, item.texto().length()) > 8) frases.add(item.texto());
        int ocorrencias = 0;
        for (Replica replica : replicas) {
            try (var ficheiros = Files.walk(replica.pasta())) {
                for (Path ficheiro : ficheiros.filter(Files::isRegularFile).toList()) {
                    String dados = new String(Files.readAllBytes(ficheiro), StandardCharsets.UTF_8);
                    for (String frase : frases) {
                        if (dados.contains(frase)) {
                            ocorrencias++;
                            texto.append("Texto do diário encontrado em ").append(ficheiro.getFileName())
                                    .append(" de ").append(replica.id()).append('\n');
                        }
                    }
                }
            }
        }
        texto.append("Ocorrências de texto em claro: ").append(ocorrencias).append('\n');
    }

    // Agrega as falhas de hash ou autenticação e os desafios falhados por réplica.
    private static void integridade(StringBuilder texto, List<Evento> eventos) {
        texto.append("\n=== Integridade ===\n");
        Map<String, int[]> contagens = new TreeMap<>();
        for (Evento evento : eventos) {
            if (!evento.nome().equals("INTEGRIDADE") && !evento.nome().equals("POSSE_FALHOU")) continue;
            String[] c = evento.detalhe().split(";", 3);
            if (c.length < 2) continue;
            int[] valores = contagens.computeIfAbsent(c[1], id -> new int[2]);
            valores[evento.nome().equals("INTEGRIDADE") ? 0 : 1]++;
        }
        if (contagens.isEmpty()) texto.append("Sem eventos INTEGRIDADE ou POSSE_FALHOU.\n");
        contagens.forEach((id, c) -> texto.append(id).append(" INTEGRIDADE=").append(c[0])
                .append(" POSSE_FALHOU=").append(c[1]).append('\n'));
    }

    // Lê as linhas de um diário existente usando o formato do líder.
    private static List<Registo> lerDiario(Path ficheiro) throws IOException {
        return Files.exists(ficheiro) ? Files.readAllLines(ficheiro).stream()
                .filter(s -> !s.isBlank()).map(Registo::fromLine).toList() : List.of();
    }

    // Lê o log sem separar os campos interiores do detalhe.
    private static List<Evento> lerEventos(Path ficheiro) throws IOException {
        List<Evento> eventos = new ArrayList<>();
        if (!Files.exists(ficheiro)) return eventos;
        for (String linha : Files.readAllLines(ficheiro)) {
            String[] c = linha.split(";", 3);
            if (c.length == 3) eventos.add(new Evento(Long.parseLong(c[0]), c[1], c[2]));
        }
        return eventos;
    }
}
