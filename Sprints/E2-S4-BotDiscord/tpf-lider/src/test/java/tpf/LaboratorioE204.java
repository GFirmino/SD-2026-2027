package tpf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Ensaio local com processos Java de réplica, sem credenciais do Discord. */
public final class LaboratorioE204 implements AutoCloseable {
    private final Path pasta;
    private final Path classesReplica;
    private final String endereco;
    private final int porto;
    private final Map<String, Process> processos = new HashMap<>();
    private final Map<String, Long> quotas = new HashMap<>();
    private RedeReplicas rede;

    // Cria um ensaio numa pasta nova e usa um porto reservado para o laboratório.
    private LaboratorioE204(Path pasta, Path classesReplica, String endereco, int porto) throws IOException {
        this.pasta = Files.createDirectory(pasta);
        this.classesReplica = classesReplica.toAbsolutePath().normalize();
        this.endereco = endereco;
        this.porto = porto;
    }

    // Corre uma sessão de manutenção, recuperação, convergência ou colocação.
    public static void main(String[] args) throws Exception {
        if (args.length == 4 && "lider-filho".equals(args[0])) {
            liderFilho(Path.of(args[1]), Path.of(args[2]), Integer.parseInt(args[3]));
            return;
        }
        if (args.length != 5) {
            System.err.println("Uso: LaboratorioE204 <manutencao|recuperacao|colocacao|falha-replica|falha-lider|falha1|falha3|falha4> <pastaNova> <classesReplica> <IPv4> <porto>");
            System.exit(2);
        }
        try (LaboratorioE204 lab = new LaboratorioE204(Path.of(args[1]), Path.of(args[2]), args[3],
                Integer.parseInt(args[4]))) {
            switch (args[0]) {
                case "manutencao" -> lab.manutencao();
                case "recuperacao" -> lab.recuperacao();
                case "colocacao" -> lab.colocacao();
                case "falha-replica" -> lab.falhaDuranteRajada();
                case "falha-lider" -> lab.falhaDoLider();
                case "falha1" -> lab.falhaQuota();
                case "falha3" -> lab.falhaAck();
                case "falha4" -> lab.falhaSuspeita();
                default -> throw new IllegalArgumentException("Ensaio desconhecido: " + args[0]);
            }
        }
    }

    // Verifica reposição após morte, FETCH sem cache, regresso, excesso e mudanças de R.
    private void manutencao() throws Exception {
        Path dados = pasta.resolve("dados-lider");
        abrir(dados);
        iniciarABC();
        escrever(90, 0);
        esperar("90 registos com três cópias", () -> completo(90, 3));
        EntradaCatalogo primeira = rede.catalogo.entradas().get(0);
        iniciar("D", 10_485_760, false, 0);
        esperar("D ligada", () -> viva("D"));
        for (String extensao : List.of(".bin", ".hdr")) {
            Files.delete(dados.resolve("selados").resolve(primeira.chunkId() + extensao));
        }
        long falha = System.currentTimeMillis();
        parar("A");
        Files.writeString(dados.resolve("falhas.txt"), "A;" + falha + "\n");
        esperar("SUSPEITA sem reparação", () -> rede.registo.estado("A") == ReplicaRegistry.EstadoReplica.SUSPEITA);
        exigir(!rede.catalogo.copias(primeira.chunkId()).contains("D"), "D recebeu durante SUSPEITA");
        esperar("morte e reposição em D", () -> rede.registo.estado("A") == ReplicaRegistry.EstadoReplica.MORTA
                && rede.catalogo.copiasNaoMortas(primeira.chunkId(), rede.registo).contains("D"));
        esperar("todos os chunks voltaram a R", () -> completo(90, 3));
        exigir(Files.readString(dados.resolve("eventos-lider.txt")).contains(";REPARACAO;" + primeira.chunkId() + ";B;D")
                        || Files.readString(dados.resolve("eventos-lider.txt")).contains(";REPARACAO;" + primeira.chunkId() + ";C;D"),
                "Não foi observada reparação por FETCH");
        iniciar("A", quotas.get("A"), false, 0);
        esperar("regresso e remoção do excesso", () -> viva("A") && completo(90, 3)
                && rede.catalogo.entradas().stream().allMatch(e -> e.replicas().size() == 3));

        for (int alvo : new int[] {2, 4, 3}) {
            long inicio = System.nanoTime();
            rede.reconciler.configurarR(alvo);
            esperar("convergência para R=" + alvo, () -> completo(90, alvo));
            System.out.println("METRICA;R=" + alvo + ";convergencia_ms=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - inicio));
        }
        iniciar("E", 10_485_760, false, 0);
        esperar("E ligada", () -> viva("E"));
        escrever(200, 0);
        esperar("200 registos novos replicados", () -> completo(290, 3));
        var novos = rede.catalogo.entradas().stream().filter(e -> e.lsnDe() > 90).toList();
        long emE = novos.stream().filter(e -> e.replicas().contains("E")).count();
        System.out.println("METRICA;chunks_novos=" + novos.size() + ";chunks_em_E=" + emE);
        referencia(dados, dados);
        relatorio(dados, "A", "B", "C", "D", "E");
    }

    // Valida restauração de uma pasta que recebe apenas a chave mestra e o registo das réplicas.
    private void recuperacao() throws Exception {
        Path dados = pasta.resolve("dados-lider");
        abrir(dados);
        iniciarABC();
        esperar("primeiros manifestos", () -> versao("A") > 0);
        String antigo = Files.readString(manifesto("A"));
        escrever(90, 0);
        esperar("90 registos duráveis", () -> completo(90, 3));
        iniciar("D", 10_485_760, false, 0);
        esperar("D ligada", () -> viva("D"));
        esperar("primeiro registo persistido nas réplicas", () -> List.of("A", "B", "C", "D").stream()
                .allMatch(id -> Files.isRegularFile(manifesto(id).resolveSibling("registada"))));
        long falhouA = System.currentTimeMillis();
        parar("A");
        Files.writeString(dados.resolve("falhas.txt"), "A;" + falhouA + "\n");
        esperar("A morta e 90 LSN novamente com três cópias", () -> rede.registo.estado("A") == ReplicaRegistry.EstadoReplica.MORTA
                && completo(90, 3));
        iniciar("A", quotas.get("A"), false, 0);
        esperar("A regressou e excesso foi removido", () -> viva("A") && completo(90, 3)
                && rede.catalogo.entradas().stream().allMatch(e -> e.replicas().size() == 3));
        rede.reconciler.configurarR(4);
        esperar("quatro cópias de cada chunk", () -> completo(90, 4));
        esperar("manifestos novos em B, C e D", () -> versao("B") > Wire.Manifesto.decode(antigo).versao()
                && versao("C") > Wire.Manifesto.decode(antigo).versao() && versao("D") > Wire.Manifesto.decode(antigo).versao());
        var entradas = rede.catalogo.entradas();
        exigir(entradas.size() >= 3, "São precisos três chunks no ensaio de adulteração");
        String primeiro = entradas.get(0).chunkId();
        String segundo = entradas.get(1).chunkId();
        String terceiro = entradas.get(2).chunkId();

        // Chunks cifrados de uma pasta criada por este ensaio isolado.
        Path emB = bin("B", primeiro);
        byte[] adulterado = Files.readAllBytes(emB);
        adulterado[0] ^= 1;
        Files.write(emB, adulterado);
        Recovery.Obtencao tentativa = rede.recovery.pedirChunk(entradas.get(0), List.of("B"), true);
        exigir(tentativa.corrompidas().contains("B"), "Hash adulterado não foi rejeitado");
        Recovery.Resultado parcial = rede.recovery.recuperarIntervalo(2, 16);
        exigir(parcial.registos().size() == 15 && parcial.faltam().isEmpty(), "Recuperação parcial incompleta");

        byte[] c1 = Files.readAllBytes(bin("C", primeiro));
        Files.write(bin("C", primeiro), Files.readAllBytes(bin("C", segundo)));
        Files.write(bin("C", segundo), c1);
        for (String id : List.of(primeiro, segundo, terceiro)) Files.delete(bin("D", id));
        long versaoAntes = versao("B");

        Path restaurado = Files.createDirectory(pasta.resolve("recuperado"));
        escrever(5, 0);
        referencia(dados, restaurado);
        exigir(Files.readAllLines(dados.resolve("registos.log")).size() == 95, "A referência devia ter 95 registos");
        Files.copy(dados.resolve("master.key"), restaurado.resolve("master.key"));
        Files.copy(dados.resolve("replicas.txt"), restaurado.resolve("replicas.txt"));

        // Conserva as réplicas e usa outra pasta em vez de apagar dados do utilizador.
        parar("A");
        rede.close();
        rede = null;
        Ficheiros.escreverAtomico(manifesto("A"), antigo);
        if (Boolean.getBoolean("tpf.falha5")) {
            for (String id : List.of("B", "C", "D")) parar(id);
            iniciar("A", quotas.get("A"), false, 0);
            var arranques = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                var regressos = arranques.submit(() -> {
                    Thread.sleep(1800);
                    for (String id : List.of("B", "C", "D")) iniciar(id, quotas.get(id), false, 0);
                    return null;
                });
                abrir(restaurado);
                regressos.get(10, TimeUnit.SECONDS);
            } finally {
                arranques.shutdownNow();
            }
        } else {
            iniciar("A", quotas.get("A"), false, 0);
            abrir(restaurado);
        }
        int recuperados = Files.readAllLines(restaurado.resolve("registos.log")).size();
        if (Boolean.getBoolean("tpf.falha5")) {
            exigir(recuperados < 90, "A falha 5 devia usar um manifesto antigo");
            System.out.println("METRICA;falha5;registos_recuperados=" + recuperados);
            relatorio(restaurado, "A", "B", "C", "D");
            return;
        }
        exigir(recuperados == 90, "Esperados LSN 1–90, encontrados " + recuperados);
        exigir(rede.store().registar("10", "20", "Registo novo depois da recuperação") == 91,
                "O líder não retomou no LSN 91");
        esperar("novo manifesto superior", () -> versao("B") > versaoAntes);
        System.out.println("METRICA;recuperados=" + recuperados + ";proximo_lsn=91;lsn_antigos_perdidos=91-95");
        Path diario = restaurado.resolve("registos.log");
        // Mede a perda antes de reutilizar um LSN que não sobreviveu ao disco.
        Path medicao = Files.createDirectory(pasta.resolve("medicao"));
        for (String ficheiro : List.of("catalogo.txt", "eventos-lider.txt", "registos-referencia.log", "eventos-referencia.txt")) {
            Files.copy(restaurado.resolve(ficheiro), medicao.resolve(ficheiro));
        }
        var linhas = Files.readAllLines(diario);
        Files.write(medicao.resolve("registos.log"), linhas.subList(0, recuperados));
        relatorio(medicao, "A", "B", "C", "D");
    }

    // Gera carga e exporta ocupação para o alfa escolhido no arranque.
    private void colocacao() throws Exception {
        Path dados = pasta.resolve("dados-lider");
        abrir(dados);
        long base = Long.getLong("tpf.ensaioQuotaBase", 0);
        if (base > 0) {
            iniciar("A", Wire.MARGEM_BYTES + 4 * base, false, 0);
            iniciar("B", Wire.MARGEM_BYTES + base, false, 0);
            iniciar("C", Wire.MARGEM_BYTES + 2 * base, false, 0);
            iniciar("D", Wire.MARGEM_BYTES + 3 * base, false, 0);
        } else {
            iniciarABC();
            iniciar("D", 10_485_760, false, 0);
        }
        esperar("quatro réplicas", () -> viva("A") && viva("B") && viva("C") && viva("D"));
        escrever(400, Long.getLong("tpf.ensaioIntervalo", 50));
        esperar("selagem final de 400 registos", () -> rede.catalogo.entradas().stream().anyMatch(e -> e.lsnAte() == 400));
        if (base > 0) {
            esperar("pressão de quota", () -> contem(dados.resolve("eventos-lider.txt"), ";SUBREPLICADO;"));
            esperar("escritas terminadas", () -> rede.catalogo.entradas().stream().noneMatch(e -> e.replicas().isEmpty())
                    || contem(dados.resolve("eventos-lider.txt"), ";MANIFESTO;"));
        } else {
            esperar("três cópias de todos os chunks", () -> completo(400, 3));
        }
        referencia(dados, dados);
        System.out.println("METRICA;alfa=" + Wire.ALFA);
        relatorio(dados, "A", "B", "C", "D");
    }


    // Falha uma réplica durante uma rajada e aguarda convergência antes e depois do regresso.
    private void falhaDuranteRajada() throws Exception {
        Path dados = pasta.resolve("dados-lider");
        abrir(dados);
        iniciarABC();
        String id = System.getProperty("tpf.ensaioReplica", "A");
        if (!List.of("A", "B", "C").contains(id)) throw new IllegalArgumentException("Escolhe A, B ou C");
        long intervalo = Long.getLong("tpf.ensaioIntervalo", 100);
        var carga = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var escrita = carga.submit(() -> {
                escrever(300, intervalo);
                return null;
            });
            esperar("primeiro chunk durável", () -> rede.catalogo.entradas().stream().anyMatch(e ->
                    e.estado() == EntradaCatalogo.Estado.DURAVEL && e.replicas().contains(id)));
            iniciar("D", 10_485_760, false, 0);
            esperar("D ligada", () -> viva("D"));
            long falha = System.currentTimeMillis();
            parar(id);
            Files.writeString(dados.resolve("falhas.txt"), id + ";" + falha + "\n");
            escrita.get(120, TimeUnit.SECONDS);
            esperar("300 registos e reposição", () -> completo(300, 3));
            iniciar(id, quotas.get(id), false, 0);
            esperar("regresso e excesso removido", () -> viva(id) && completo(300, 3)
                    && rede.catalogo.entradas().stream().allMatch(e -> e.replicas().size() == 3));
            esperar("regresso processado", () -> contem(dados.resolve("eventos-lider.txt"), ";REMOVIDO;"));
            System.out.println("METRICA;falha_durante_rajada=" + id + ";registos=300");
            referencia(dados, dados);
            relatorio(dados, "A", "B", "C", "D");
        } finally {
            carga.shutdownNow();
        }
    }


    // Executa uma rajada num JVM separado para a falha do líder ser uma paragem real.
    private void falhaDoLider() throws Exception {
        Path dados = pasta.resolve("dados-lider");
        Path tokens = Files.createDirectory(pasta.resolve("tokens"));
        Path consola = pasta.resolve("consola-lider.txt");
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        long intervalo = Long.getLong("tpf.ensaioIntervalo", 100);
        List<String> comando = new ArrayList<>(List.of(java.toString(), "-Xmx192m",
                "-Dfile.encoding=UTF-8", "-Dtpf.periodoHbMs=" + Wire.PERIODO_HB_MS,
                "-Dtpf.suspeitaMs=" + Wire.SUSPEITA_MS, "-Dtpf.mortaMs=" + Wire.MORTA_MS,
                "-Dtpf.selagemMs=" + Wire.SELAGEM_MS, "-Dtpf.chunkMaxBytes=" + Wire.CHUNK_MAX_BYTES,
                "-Dtpf.reconciliacao=" + Wire.RECONCILIACAO_MS, "-Dtpf.ackTimeoutMs=" + Wire.ACK_TIMEOUT_MS,
                "-Dtpf.manifesto=" + Wire.MANIFESTO_MS, "-Dtpf.ensaioIntervalo=" + intervalo,
                "-cp", System.getProperty("java.class.path"), LaboratorioE204.class.getName(),
                "lider-filho", dados.toString(), tokens.toString(), Integer.toString(porto)));
        Process lider = new ProcessBuilder(comando).redirectErrorStream(true)
                .redirectOutput(consola.toFile()).start();
        try {
            esperar("hub filho", () -> Files.isRegularFile(tokens.resolve("D.txt")));
            for (String id : List.of("A", "B", "C", "D")) {
                iniciarComToken(id, 10_485_760, false, 0, Files.readString(tokens.resolve(id + ".txt")));
                Files.delete(tokens.resolve(id + ".txt"));
            }
            Path eventos = dados.resolve("eventos-lider.txt");
            esperar("réplicas do líder filho", () -> List.of("A", "B", "C", "D").stream()
                    .allMatch(id -> contem(eventos, id + " NOVA -> VIVA")));
            esperar("manifesto anterior a rajada", () -> versao("A") > 0);
            String antigo = Files.readString(manifesto("A"));
            lider.getOutputStream().write('\n');
            lider.getOutputStream().flush();
            esperar("LSN 100 durante a rajada", () -> contem(eventos, "REGISTO;lsn=100"));
            esperar("manifestos de recuperação disponíveis", () -> versao("A") > 1 && versao("B") > 1);
            long falhou = System.currentTimeMillis();
            lider.destroyForcibly().waitFor();
            Path restaurado = Files.createDirectory(pasta.resolve("recuperado"));
            referencia(dados, restaurado);
            Files.copy(dados.resolve("master.key"), restaurado.resolve("master.key"));
            Files.copy(dados.resolve("replicas.txt"), restaurado.resolve("replicas.txt"));
            Files.writeString(restaurado.resolve("falhas.txt"), "lider;" + falhou + "\n");
            if (Boolean.getBoolean("tpf.ensaioManifestoAntigo")) {
                parar("A");
                Ficheiros.escreverAtomico(manifesto("A"), antigo);
                iniciarComToken("A", quotas.get("A"), false, 0, null);
                System.out.println("METRICA;manifesto_antigo_regresso=" + Wire.Manifesto.decode(antigo).versao());
            }
            abrir(restaurado);
            int aceites = Files.readAllLines(restaurado.resolve("registos-referencia.log")).size();
            int repostos = Files.readAllLines(restaurado.resolve("registos.log")).size();
            exigir(repostos > 0 && repostos <= aceites, "Recuperação incompatível com a referência");
            esperar("convergência depois de recuperar o líder", () -> completo(repostos, 3));
            System.out.println("METRICA;paragem_lider;aceites=" + aceites + ";recuperados=" + repostos
                    + ";perdidos=" + (aceites - repostos));
            relatorio(restaurado, "A", "B", "C", "D");
        } finally {
            if (lider.isAlive()) lider.destroyForcibly().waitFor();
        }
    }

    // Modo filho do ensaio. Usa o mesmo hub, armazenamento e reconciliador da aplicação.
    private static void liderFilho(Path dados, Path tokens, int porto) throws Exception {
        try (RedeReplicas rede = RedeReplicas.abrir(dados, porto)) {
            for (String id : List.of("A", "B", "C", "D")) {
                Ficheiros.escreverAtomico(tokens.resolve(id + ".txt"), rede.hub.gerarToken());
            }
            if (System.in.read() < 0) return;
            long intervalo = Long.getLong("tpf.ensaioIntervalo", 100);
            for (int i = 1; i <= 300; i++) {
                rede.store().registar("10", "20", "Rajada do líder " + i + " | " + "0123456789abcdef".repeat(16));
                if (intervalo > 0) Thread.sleep(intervalo);
            }
            System.in.read();
        }
    }

    // Provoca sobreposição de STORE quando a reserva é desativada e a réplica ainda não anunciou a ocupação.
    private void falhaQuota() throws Exception {
        if (!Boolean.getBoolean("tpf.falha1")) throw new IllegalArgumentException("Ativar -Dtpf.falha1=true");
        Path dados = pasta.resolve("dados-lider");
        abrir(dados);
        iniciar("A", Wire.MARGEM_BYTES + 18_000L, false, 0);
        esperar("A ligada", () -> viva("A"));
        escrever(200, 10);
        esperar("recusa de quota na réplica", () -> contem(pasta.resolve("A/eventos-A.txt"), ";QUOTA;"));
        System.out.println("METRICA;falha1;STORE recusado por quota");
        referencia(dados, dados);
        relatorio(dados, "A");
    }

    // Verifica que a falha 3 pode deixar um ACK confirmado sem nenhum par gravado pela réplica.
    private void falhaAck() throws Exception {
        Path dados = pasta.resolve("dados-lider");
        abrir(dados);
        iniciar("A", 10_485_760, true, 0);
        esperar("A ligada", () -> viva("A"));
        escrever(8, 0);
        esperar("ACK anterior à escrita", () -> rede.catalogo.entradas().stream().anyMatch(e -> e.replicas().contains("A")));
        exigir(rede.catalogo.entradas().stream().noneMatch(e -> Files.exists(bin("A", e.chunkId()))), "A gravou apesar da falha");
        System.out.println("METRICA;falha3;ACK confirmado;ficheiro ausente");
        referencia(dados, dados);
        relatorio(dados, "A");
    }

    // Suspende apenas o envio de heartbeats para reproduzir perda de atividade sem matar a ligação.
    private void falhaSuspeita() throws Exception {
        Path dados = pasta.resolve("dados-lider");
        abrir(dados);
        iniciar("A", 10_485_760, false, 1200);
        iniciar("B", 8_388_608, false, 0);
        iniciar("C", 6_291_456, false, 0);
        esperar("A, B e C ligadas", () -> viva("A") && viva("B") && viva("C"));
        escrever(12, 0);
        esperar("chunk inicial", () -> completo(12, 3));
        iniciar("D", 10_485_760, false, 0);
        esperar("D ligada", () -> viva("D"));
        esperar("A suspeita", () -> rede.registo.estado("A") == ReplicaRegistry.EstadoReplica.SUSPEITA);
        if (Boolean.getBoolean("tpf.falha4")) {
            esperar("reparação precoce", () -> contem(dados.resolve("eventos-lider.txt"), ";REPARACAO;"));
        }
        esperar("A viva de novo", () -> viva("A"));
        exigir(!contem(dados.resolve("eventos-lider.txt"), "A SUSPEITA -> MORTA"), "A ficou MORTA durante a pausa");
        if (!Boolean.getBoolean("tpf.falha4")) {
            exigir(!contem(dados.resolve("eventos-lider.txt"), ";REPARACAO;"), "SUSPEITA provocou reparação normal");
        }
        System.out.println("METRICA;falha4=" + Boolean.getBoolean("tpf.falha4") + ";reparacao="
                + contem(dados.resolve("eventos-lider.txt"), ";REPARACAO;"));
        referencia(dados, dados);
        relatorio(dados, "A", "B", "C", "D");
    }

    // Abre a mesma implementação usada pelo bot para o ensaio.
    private void abrir(Path dados) throws Exception {
        rede = RedeReplicas.abrir(dados, porto);
    }

    // Arranca três destinos e espera pelos primeiros heartbeats.
    private void iniciarABC() throws Exception {
        iniciar("A", 10_485_760, false, 0);
        iniciar("B", 8_388_608, false, 0);
        iniciar("C", 6_291_456, false, 0);
        esperar("A, B e C ligadas", () -> viva("A") && viva("B") && viva("C"));
    }

    // Arranca um JVM de réplica com a pasta de trabalho e a identidade conservadas nas reinicializações.
    private void iniciar(String id, long quota, boolean ackPrematuro, long silencio) throws IOException {
        Path dir = Files.createDirectories(pasta.resolve(id));
        boolean registada = Files.isRegularFile(dir.resolve("dados-" + id).resolve("registada"));
        iniciarComToken(id, quota, ackPrematuro, silencio, registada ? null : rede.hub.gerarToken());
    }

    // Permite receber o token de um líder que corre num processo de ensaio separado.
    private void iniciarComToken(String id, long quota, boolean ackPrematuro, long silencio, String token) throws IOException {
        Path dir = Files.createDirectories(pasta.resolve(id));
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> comando = new ArrayList<>(List.of(java.toString(), "-Xmx96m",
                "-Dtpf.periodoHbMs=" + Wire.PERIODO_HB_MS, "-Dtpf.backoffMinMs=100", "-Dtpf.backoffMaxMs=500",
                "-Dtpf.falha3=" + ackPrematuro, "-Dtpf.ensaioSilencioHbMs=" + silencio,
                "-Dtpf.ensaioAtrasoStoreMs=" + Long.getLong("tpf.ensaioAtrasoStoreMs", 0),
                "-cp", classesReplica.toString(), "tpf.ReplicaService", id, "ws://" + endereco + ":" + porto,
                Long.toString(quota)));
        if (token != null) comando.add(token);
        Process replica = new ProcessBuilder(comando).directory(dir.toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(dir.resolve("consola.txt").toFile())).start();
        processos.put(id, replica);
        quotas.put(id, quota);
    }

    // Provoca uma paragem abrupta apenas num processo que o próprio ensaio iniciou.
    private void parar(String id) throws InterruptedException {
        Process replica = processos.remove(id);
        if (replica != null && replica.isAlive()) replica.destroyForcibly().waitFor();
    }

    // Gera carga reproduzível com textos de tamanho fixo.
    private void escrever(int quantidade, long intervalo) throws Exception {
        for (int i = 0; i < quantidade; i++) {
            rede.store().registar("10", "20", "Laboratório Sprint 4 " + (i + 1) + " | " + "0123456789abcdef".repeat(16));
            if (intervalo > 0 && i < quantidade - 1) Thread.sleep(intervalo);
        }
    }

    // Confirma o último LSN selado e exatamente o alvo em cópias utilizáveis.
    private boolean completo(long lsn, int r) {
        var entradas = rede.catalogo.entradas();
        return entradas.stream().anyMatch(e -> e.lsnAte() == lsn)
                && entradas.stream().allMatch(e -> e.estado() == EntradaCatalogo.Estado.DURAVEL
                && rede.catalogo.copiasNaoMortas(e.chunkId(), rede.registo).size() == r);
    }

    // Confirma simultaneamente heartbeat e sessão atual.
    private boolean viva(String id) {
        return rede.hub.ligada(id) && rede.registo.estado(id) == ReplicaRegistry.EstadoReplica.VIVA;
    }

    // Resolve o ficheiro local de manifesto da réplica.
    private Path manifesto(String id) {
        return pasta.resolve(id).resolve("dados-" + id).resolve("manifesto.bin");
    }

    // Consulta a versão guardada para sincronizar o ensaio com a rede.
    private long versao(String id) {
        try {
            return Wire.Manifesto.decode(Files.readString(manifesto(id))).versao();
        } catch (IOException | IllegalArgumentException exception) {
            return 0;
        }
    }

    // Resolve o caminho de um binário para uma alteração controlada no ensaio.
    private Path bin(String id, String chunk) {
        return pasta.resolve(id).resolve("dados-" + id).resolve(chunk + ".bin");
    }

    // Copia a referência usada para medir os LSN perdidos.
    private static void referencia(Path origem, Path destino) throws IOException {
        Files.copy(origem.resolve("registos.log"), destino.resolve("registos-referencia.log"));
        Files.copy(origem.resolve("eventos-lider.txt"), destino.resolve("eventos-referencia.txt"));
    }

    // Executa as seis verificações com as pastas da sessão.
    private void relatorio(Path lider, String... ids) throws IOException {
        List<String> args = new ArrayList<>(List.of(lider.toString()));
        Arrays.stream(ids).map(id -> pasta.resolve(id).toString()).forEach(args::add);
        if (Files.exists(lider.resolve("falhas.txt"))) args.add(lider.resolve("falhas.txt").toString());
        ArquivoCheck.main(args.toArray(String[]::new));
    }

    // Consulta um trecho do log que ainda pode estar a ser criado.
    private static boolean contem(Path log, String evento) {
        try {
            return Files.readString(log).contains(evento);
        } catch (IOException exception) {
            return false;
        }
    }

    // Espera por um estado observável até um limite para o ensaio poder falhar com diagnóstico.
    private static void esperar(String etapa, BooleanSupplier pronto) throws InterruptedException {
        long fim = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        while (!pronto.getAsBoolean()) {
            exigir(System.nanoTime() < fim, "Tempo esgotado: " + etapa);
            Thread.sleep(25);
        }
    }

    // Permite falhar também quando a JVM corre sem -ea.
    private static void exigir(boolean condicao, String motivo) {
        if (!condicao) throw new AssertionError(motivo);
    }

    // Termina todos os filhos e o hub, mantendo os ficheiros de evidência do ensaio.
    @Override
    public void close() {
        for (Process filho : processos.values()) if (filho.isAlive()) filho.destroyForcibly();
        if (rede != null) rede.close();
    }
}
