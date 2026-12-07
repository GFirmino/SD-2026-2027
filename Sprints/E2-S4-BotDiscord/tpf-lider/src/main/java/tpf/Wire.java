package tpf;

import java.nio.file.Path;

public final class Wire {
    public static final int CHUNK_MAX_BYTES = Integer.getInteger("tpf.chunkMaxBytes", 65536);
    public static final int PAD_BYTES = Integer.getInteger("tpf.padBytes", 4096);
    public static final long SELAGEM_MS = Long.getLong("tpf.selagemMs", 5000);
    public static final Path DATA_DIR = Path.of(System.getProperty("tpf.dataDir", "dados-lider"));

    // Hub, réplicas e escrita replicada.
    public static final int PORTO = Integer.getInteger("tpf.porto", 8765);
    public static final long PERIODO_HB_MS = Long.getLong("tpf.periodoHbMs", 2000);
    public static final long SUSPEITA_MS = Long.getLong("tpf.suspeitaMs", 6000);
    public static final long MORTA_MS = Long.getLong("tpf.mortaMs", 10000);
    public static final long TOKEN_VALIDADE_MS = Long.getLong("tpf.tokenValidadeMs", 600000);
    public static final int R = Integer.getInteger("tpf.r", 3);
    public static final int W_MIN = Integer.getInteger("tpf.wMin", 2);
    public static final long ACK_TIMEOUT_MS = Long.getLong("tpf.ackTimeoutMs", 4000);
    public static final int MAX_RONDAS = Integer.getInteger("tpf.maxRondas", 3);
    public static final long MARGEM_BYTES = Long.getLong("tpf.margemBytes", 65536);
    public static final double ALFA = Double.parseDouble(System.getProperty("tpf.alfa", "1.0"));
    public static final long BACKOFF_MIN_MS = Long.getLong("tpf.backoffMinMs", 1000);
    public static final long BACKOFF_MAX_MS = Long.getLong("tpf.backoffMaxMs", 30000);

    public static final long RECONCILIACAO_MS = Long.getLong("tpf.reconciliacao", 5000);
    public static final long MANIFESTO_MS = Long.getLong("tpf.manifesto", 5000);
    public static final long ESPERA_MANIFESTO_MS = Long.getLong("tpf.esperaManifesto", 10000);
    public static final int REPARACOES_POR_RONDA = Integer.getInteger("tpf.reparacoes", 20);
    public static final int DESAFIOS_POR_CHUNK = 8;
    public static final int DESAFIO_BYTES = 1024;

    public static final String TOPICO_LIDER = "tpf-lider";
    public static final String TOPICO_CTL = "tpf-ctl";
    public static final String PREFIXO_TOPICO_REPLICA = "tpf-r-";

    public static final String FICHEIRO_REPLICAS = "replicas.txt";
    public static final String FICHEIRO_CATALOGO = "catalogo.txt";

    static {
        if (RECONCILIACAO_MS < 1 || MANIFESTO_MS < 1 || ESPERA_MANIFESTO_MS < 1 || REPARACOES_POR_RONDA < 1) {
            throw new IllegalArgumentException("Parâmetros do reconciliador devem ser positivos.");
        }
        if (CHUNK_MAX_BYTES < 1 || PAD_BYTES < 1 || SELAGEM_MS < 1) {
            throw new IllegalArgumentException("Os limites de chunk, padding e selagem devem ser positivos.");
        }
        if (PORTO < 1 || PORTO > 65535) throw new IllegalArgumentException("tpf.porto inválido.");
        if (PERIODO_HB_MS < 1 || SUSPEITA_MS <= PERIODO_HB_MS || MORTA_MS <= SUSPEITA_MS) {
            throw new IllegalArgumentException("É preciso PERIODO_HB_MS < SUSPEITA_MS < MORTA_MS.");
        }
        if (R < 1 || W_MIN < 1 || ACK_TIMEOUT_MS < 1 || MAX_RONDAS < 1 || TOKEN_VALIDADE_MS < 1) {
            throw new IllegalArgumentException("R, W_MIN, ACK_TIMEOUT_MS, MAX_RONDAS e TOKEN_VALIDADE_MS devem ser positivos.");
        }
        if (MARGEM_BYTES < 0 || ALFA < 0 || BACKOFF_MIN_MS < 1 || BACKOFF_MAX_MS < BACKOFF_MIN_MS) {
            throw new IllegalArgumentException("MARGEM_BYTES, ALFA ou limites de backoff inválidos.");
        }
    }

    // Deriva o tópico em que o líder envia mensagens dirigidas à réplica indicada.
    public static String topicoReplica(String id) {
        return PREFIXO_TOPICO_REPLICA + id;
    }

    // Impede instanciar a classe que reúne as constantes e propriedades do protocolo.
    private Wire() { }
    public static final String FETCH = "FETCH";
    public static final String DATA = "DATA";
    public static final String DELETE = "DELETE";
    public static final String MANIFESTO = "MANIFESTO";
    public static final String MANIFESTO_PEDIDO = "MANIFESTO?";
    public static final String INVENTARIO_PEDIDO = "INVENTARIO?";
    public static final String POSSE_PEDIDO = "POSSE?";
    public static final String POSSE = "POSSE";
    public static final String REGISTO_OK = "REGISTO_OK";
    public static final String HB_PEDIDO = "HB?";
    public static final String HB_RESPOSTA = "HB!";

    // Confirma o tipo e a quantidade de campos antes de interpretar valores.
    private static String[] campos(String texto, String tipo, int n) {
        String[] campos = texto.split(";", -1);
        if (campos.length != n || !tipo.equals(campos[0])) {
            throw new IllegalArgumentException("Mensagem " + tipo + " inválida");
        }
        return campos;
    }

    // Os identificadores de chunks também são nomes de ficheiros.
    public static String chunkId(String id) {
        if (!id.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("chunkId inválido");
        return id;
    }

    // Vincula a resposta ao pedido e, quando dirigido, ao ID autenticado da ligação.
    public static String pedido(String id) {
        if (!id.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("pedido inválido");
        return id;
    }

    public record Fetch(String pedido, String chunkId) {
        // Formata o pedido de bytes de um chunk.
        public String encode() { return String.join(";", FETCH, pedido, chunkId); }

        // Lê e valida os identificadores da mensagem FETCH.
        public static Fetch decode(String texto) {
            String[] c = campos(texto, FETCH, 3);
            return new Fetch(Wire.pedido(c[1]), Wire.chunkId(c[2]));
        }
    }

    // Cabeçalho e binário cifrado. O protocolo transporta os três arrays em Base64.
    public record Bloco(String chunkId, int versaoChave, String salt, String nonce, String dados) {
        // Lê os cinco campos presentes em respostas DATA e em manifestos.
        private static Bloco ler(String[] c, int i) {
            return new Bloco(Wire.chunkId(c[i]), Integer.parseInt(c[i + 1]), c[i + 2], c[i + 3], c[i + 4]);
        }

        // Formata a parte comum de uma mensagem com bytes cifrados.
        private String campos() {
            return String.join(";", chunkId, Integer.toString(versaoChave), salt, nonce, dados);
        }
    }

    public record Data(String replica, String pedido, Bloco bloco) {
        // Devolve os bytes guardados em resposta a um FETCH.
        public String encode() { return String.join(";", DATA, replica, pedido, bloco.campos()); }

        // Extrai o pedido, a identidade declarada e os quatro campos criptográficos.
        public static Data decode(String texto) {
            String[] c = campos(texto, DATA, 8);
            return new Data(c[1], Wire.pedido(c[2]), Bloco.ler(c, 3));
        }
    }

    public record Delete(String chunkId) {
        // Formata a ordem de remoção de uma cópia.
        public String encode() { return DELETE + ";" + chunkId; }

        // Valida o ID antes de a réplica resolver os nomes dos ficheiros.
        public static Delete decode(String texto) {
            return new Delete(Wire.chunkId(campos(texto, DELETE, 2)[1]));
        }
    }

    public record Manifesto(long versao, Bloco bloco) {
        // Formata o envelope enviado pelo líder e guardado sem a chave.
        public String encode() { return MANIFESTO + ";" + versao + ";" + bloco.campos(); }

        // Interpreta a versão exterior e os metadados do envelope.
        public static Manifesto decode(String texto) {
            String[] c = campos(texto, MANIFESTO, 7);
            long versao = Long.parseLong(c[1]);
            if (versao < 1) throw new IllegalArgumentException("Versão do manifesto inválida");
            return new Manifesto(versao, Bloco.ler(c, 2));
        }
    }

    public record ManifestoResposta(String replica, String pedido, Manifesto manifesto) {
        // Acrescenta identidade e correlação à variante de resposta em tpf-lider.
        public String encode() {
            return String.join(";", MANIFESTO, replica, pedido, Long.toString(manifesto.versao()), manifesto.bloco().campos());
        }

        // Lê a resposta da réplica, que ecoa o pedido de recuperação.
        public static ManifestoResposta decode(String texto) {
            String[] c = campos(texto, MANIFESTO, 9);
            return new ManifestoResposta(c[1], Wire.pedido(c[2]), new Manifesto(Long.parseLong(c[3]), Bloco.ler(c, 4)));
        }
    }

    public record PedidoManifesto(String pedido) {
        // Difunde o pedido de manifesto durante a recuperação.
        public String encode() { return MANIFESTO_PEDIDO + ";" + pedido; }

        // Lê o pedido a ecoar na resposta.
        public static PedidoManifesto decode(String texto) {
            return new PedidoManifesto(Wire.pedido(campos(texto, MANIFESTO_PEDIDO, 2)[1]));
        }
    }

    public record PedidoInventario(String pedido) {
        // Pede uma lista atualizada de chunks.
        public String encode() { return INVENTARIO_PEDIDO + ";" + pedido; }

        // Lê o identificador do pedido de inventário.
        public static PedidoInventario decode(String texto) {
            return new PedidoInventario(Wire.pedido(campos(texto, INVENTARIO_PEDIDO, 2)[1]));
        }
    }

    public record Inventario(String replica, String pedido, java.util.List<String> chunkIds) {
        // Copia a lista para não alterar uma resposta depois de preparada.
        public Inventario { chunkIds = java.util.List.copyOf(chunkIds); }

        // O pedido "-" identifica um inventário espontâneo.
        public String encode() {
            return String.join(";", "INVENTARIO", replica, pedido, Integer.toString(chunkIds.size()), String.join(",", chunkIds));
        }

        // Verifica a contagem, rejeita duplicados e valida os nomes dos chunks.
        public static Inventario decode(String texto) {
            String[] c = campos(texto, "INVENTARIO", 5);
            java.util.List<String> ids = c[4].isEmpty() ? java.util.List.of() : java.util.List.of(c[4].split(",", -1));
            if (Integer.parseInt(c[3]) != ids.size() || new java.util.HashSet<>(ids).size() != ids.size()) {
                throw new IllegalArgumentException("Contagem do inventário inválida");
            }
            ids.forEach(Wire::chunkId);
            return new Inventario(c[1], Wire.pedido(c[2]), ids);
        }
    }

    public record PedidoPosse(String pedido, String chunkId, long inicio, int comprimento, String nonce) {
        // Envia um desafio de posse com o intervalo do ciphertext e um nonce de uso único.
        public String encode() {
            return String.join(";", POSSE_PEDIDO, pedido, chunkId, Long.toString(inicio), Integer.toString(comprimento), nonce);
        }

        // Limita o tamanho da leitura remota e rejeita posições negativas.
        public static PedidoPosse decode(String texto) {
            String[] c = campos(texto, POSSE_PEDIDO, 6);
            long inicio = Long.parseLong(c[3]);
            int comprimento = Integer.parseInt(c[4]);
            if (inicio < 0 || comprimento < 1 || comprimento > 1024 || Mensagens.deB64(c[5]).length != 32) {
                throw new IllegalArgumentException("Intervalo ou nonce do desafio inválido");
            }
            return new PedidoPosse(Wire.pedido(c[1]), Wire.chunkId(c[2]), inicio, comprimento, c[5]);
        }
    }

    public record Posse(String replica, String pedido, String hash) {
        // Devolve o SHA-256 do nonce seguido dos bytes guardados.
        public String encode() { return String.join(";", POSSE, replica, pedido, hash); }

        // Lê a resposta a um desafio, validando a forma do hash.
        public static Posse decode(String texto) {
            String[] c = campos(texto, POSSE, 4);
            return new Posse(c[1], Wire.pedido(c[2]), Wire.chunkId(c[3]));
        }
    }

}
