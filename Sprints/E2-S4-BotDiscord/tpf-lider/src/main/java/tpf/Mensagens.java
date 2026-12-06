package tpf;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/** Formato das mensagens de texto do hub: campos separados por ';' e binários em Base64. */
public final class Mensagens {
    public static final String SEP = ";";

    public static final String OLA = "OLA";
    public static final String DESAFIO = "DESAFIO";
    public static final String PROVA = "PROVA";
    public static final String SUB = "SUB";
    public static final String PUB = "PUB";
    public static final String HB = "HB";
    public static final String INVENTARIO = "INVENTARIO";
    public static final String STORE = "STORE";
    public static final String ACK = "ACK";

    public static final String PREFIXO_REGISTO = "tpf-registo|";

    // Impede instanciar a classe que reúne as operações do protocolo de texto.
    private Mensagens() { }

    // Codifica bytes em Base64 para os transportar num campo de texto da mensagem.
    public static String b64(byte[] dados) {
        return Base64.getEncoder().encodeToString(dados);
    }

    // Lança IllegalArgumentException se o texto não for Base64 válido.
    public static byte[] deB64(String texto) {
        return Base64.getDecoder().decode(texto);
    }

    // O tipo é sempre o primeiro campo.
    public static String tipo(String mensagem) {
        int i = mensagem.indexOf(';');
        return i < 0 ? mensagem : mensagem.substring(0, i);
    }

    // Parte em n campos; o último fica com o resto, mesmo que tenha ';' (caso do PUB).
    public static String[] campos(String mensagem, int n) {
        String[] c = mensagem.split(SEP, n);
        if (c.length != n) {
            throw new IllegalArgumentException("Esperava " + n + " campos em: " + resumo(mensagem));
        }
        for (String campo : c) {
            if (campo.isEmpty()) throw new IllegalArgumentException("Campo vazio em: " + resumo(mensagem));
        }
        return c;
    }

    // Evita escrever o Base64 inteiro de um STORE nos eventos.
    public static String resumo(String mensagem) {
        return mensagem.length() <= 120 ? mensagem : mensagem.substring(0, 120) + "...(" + mensagem.length() + " chars)";
    }

    // OLA;id;chavePublicaB64;token no 1.º registo, OLA;id nas ligações seguintes.
    public record Ola(String id, String chavePublicaB64, String token) {
        // Distingue um pedido de registo inicial de uma reconexão pela presença da chave pública.
        public boolean primeiroRegisto() { return chavePublicaB64 != null; }

        // Lê OLA e valida os campos exigidos no primeiro registo ou numa reconexão.
        public static Ola parse(String m) {
            String[] c = m.split(SEP, -1);
            if (!OLA.equals(c[0])) throw new IllegalArgumentException("Não é OLA: " + resumo(m));
            if (c.length == 2 && !c[1].isEmpty()) return new Ola(c[1], null, null);
            if (c.length == 4 && !c[1].isEmpty() && !c[2].isEmpty() && !c[3].isEmpty()) return new Ola(c[1], c[2], c[3]);
            throw new IllegalArgumentException("OLA mal formado: " + resumo(m));
        }

        // Gera OLA com chave e token no primeiro registo ou apenas com o ID numa reconexão.
        public String formatar() {
            return primeiroRegisto() ? String.join(SEP, OLA, id, chavePublicaB64, token) : OLA + SEP + id;
        }
    }

    // Cria a mensagem DESAFIO com o nonce que a réplica tem de assinar.
    public static String desafio(String nonceB64) {
        return DESAFIO + SEP + nonceB64;
    }

    // Extrai o nonce da mensagem DESAFIO recebida do hub.
    public static String nonceDoDesafio(String m) {
        return campos(m, 2)[1];
    }

    public record Prova(String id, String assinaturaB64) {
        // Valida o tipo PROVA e extrai o ID e a assinatura para a autenticação.
        public static Prova parse(String m) {
            String[] c = campos(m, 3);
            if (!PROVA.equals(c[0])) throw new IllegalArgumentException("Não é PROVA: " + resumo(m));
            return new Prova(c[1], c[2]);
        }

        // Empacota o ID e a assinatura da réplica numa resposta PROVA.
        public String formatar() { return String.join(SEP, PROVA, id, assinaturaB64); }
    }

    // Texto assinado pela réplica (em UTF-8) e verificado pelo hub.
    public static String textoAssinado(String id, String nonceB64) {
        return PREFIXO_REGISTO + id + "|" + nonceB64;
    }

    // Cria o pedido SUB para receber publicações do tópico indicado.
    public static String sub(String topico) {
        return SUB + SEP + topico;
    }

    // Extrai o nome do tópico pedido numa subscrição.
    public static String topicoDoSub(String m) {
        return campos(m, 2)[1];
    }

    public record Pub(String topico, String mensagem) {
        // Lê o tópico e preserva a mensagem publicada inteira, incluindo os seus separadores.
        public static Pub parse(String m) {
            String[] c = campos(m, 3);
            if (!PUB.equals(c[0])) throw new IllegalArgumentException("Não é PUB: " + resumo(m));
            return new Pub(c[1], c[2]);
        }

        // Encapsula uma mensagem para a publicar no tópico indicado.
        public String formatar() { return String.join(SEP, PUB, topico, mensagem); }
    }

    public record Heartbeat(String id, long usados, long quota, long versaoManifesto) {
        // Mantém a forma anterior para testes e chamadas que não anunciam manifesto.
        public Heartbeat(String id, long usados, long quota) { this(id, usados, quota, 0); }

        // Lê o ID, os bytes ocupados e a quota do heartbeat e rejeita valores negativos.
        public static Heartbeat parse(String m) {
            String[] c = m.split(";", -1);
            if ((c.length != 4 && c.length != 5) || !HB.equals(c[0]) || c[1].isEmpty()) {
                throw new IllegalArgumentException("HB inválido");
            }
            long usados = Long.parseLong(c[2]);
            long quota = Long.parseLong(c[3]);
            long versao = c.length == 5 ? Long.parseLong(c[4]) : 0;
            if (usados < 0 || quota < 0 || versao < 0) throw new IllegalArgumentException("HB com valores negativos.");
            return new Heartbeat(c[1], usados, quota, versao);
        }

        // Formata o heartbeat que anuncia o ID, a ocupação e a quota da réplica.
        public String formatar() {
            return String.join(SEP, HB, id, Long.toString(usados), Long.toString(quota), Long.toString(versaoManifesto));
        }
    }

    // A lista de chunks pode vir vazia (réplica nova).
    public record Inventario(String id, List<String> chunkIds) {
        // Fixa uma cópia imutável do inventário anunciado pela réplica.
        public Inventario { chunkIds = List.copyOf(chunkIds); }

        // Lê os identificadores anunciados, incluindo o caso de inventário vazio.
        public static Inventario parse(String m) {
            String[] c = m.split(SEP, -1);
            if (c.length < 2 || c.length > 3 || !INVENTARIO.equals(c[0]) || c[1].isEmpty()) {
                throw new IllegalArgumentException("INVENTARIO mal formado: " + resumo(m));
            }
            List<String> ids = c.length == 2 || c[2].isEmpty() ? List.of()
                    : Arrays.stream(c[2].split(",")).filter(s -> !s.isEmpty()).toList();
            return new Inventario(c[1], ids);
        }

        // Formata o inventário com os IDs dos chunks separados por vírgulas.
        public String formatar() { return String.join(SEP, INVENTARIO, id, String.join(",", chunkIds)); }
    }

    public record Ack(String id, String chunkId, String sha256) {
        // Lê o ID da réplica, o identificador do chunk e o hash comunicado no ACK.
        public static Ack parse(String m) {
            String[] c = campos(m, 4);
            if (!ACK.equals(c[0])) throw new IllegalArgumentException("Não é ACK: " + resumo(m));
            return new Ack(c[1], c[2], c[3]);
        }

        // Formata a confirmação de armazenamento com o ID, o chunk e o hash medido.
        public String formatar() { return String.join(SEP, ACK, id, chunkId, sha256); }
    }

    public record Store(String chunkId, String hdrB64, String binB64) {
        // Lê STORE e mantém o cabeçalho e o binário em Base64 até ao tratamento pelo serviço.
        public static Store parse(String m) {
            String[] c = campos(m, 4);
            if (!STORE.equals(c[0])) throw new IllegalArgumentException("Não é STORE: " + resumo(m));
            return new Store(c[1], c[2], c[3]);
        }

        // Prepara STORE com o ID, o cabeçalho e o binário cifrado para enviar à réplica.
        public String formatar() { return String.join(SEP, STORE, chunkId, hdrB64, binB64); }
    }

    // Mesmo formato do chunkId: hexadecimal em minúsculas.
    public static String sha256Hex(byte[] dados) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(dados));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 indisponível.", exception);
        }
    }
}
