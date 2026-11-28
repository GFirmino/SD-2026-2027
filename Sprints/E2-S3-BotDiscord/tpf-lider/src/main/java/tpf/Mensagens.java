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

    private Mensagens() { }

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
        public boolean primeiroRegisto() { return chavePublicaB64 != null; }

        public static Ola parse(String m) {
            String[] c = m.split(SEP, -1);
            if (!OLA.equals(c[0])) throw new IllegalArgumentException("Não é OLA: " + resumo(m));
            if (c.length == 2 && !c[1].isEmpty()) return new Ola(c[1], null, null);
            if (c.length == 4 && !c[1].isEmpty() && !c[2].isEmpty() && !c[3].isEmpty()) return new Ola(c[1], c[2], c[3]);
            throw new IllegalArgumentException("OLA mal formado: " + resumo(m));
        }

        public String formatar() {
            return primeiroRegisto() ? String.join(SEP, OLA, id, chavePublicaB64, token) : OLA + SEP + id;
        }
    }

    public static String desafio(String nonceB64) {
        return DESAFIO + SEP + nonceB64;
    }

    public static String nonceDoDesafio(String m) {
        return campos(m, 2)[1];
    }

    public record Prova(String id, String assinaturaB64) {
        public static Prova parse(String m) {
            String[] c = campos(m, 3);
            if (!PROVA.equals(c[0])) throw new IllegalArgumentException("Não é PROVA: " + resumo(m));
            return new Prova(c[1], c[2]);
        }

        public String formatar() { return String.join(SEP, PROVA, id, assinaturaB64); }
    }

    // Texto assinado pela réplica (em UTF-8) e verificado pelo hub.
    public static String textoAssinado(String id, String nonceB64) {
        return PREFIXO_REGISTO + id + "|" + nonceB64;
    }

    public static String sub(String topico) {
        return SUB + SEP + topico;
    }

    public static String topicoDoSub(String m) {
        return campos(m, 2)[1];
    }

    public record Pub(String topico, String mensagem) {
        public static Pub parse(String m) {
            String[] c = campos(m, 3);
            if (!PUB.equals(c[0])) throw new IllegalArgumentException("Não é PUB: " + resumo(m));
            return new Pub(c[1], c[2]);
        }

        public String formatar() { return String.join(SEP, PUB, topico, mensagem); }
    }

    public record Heartbeat(String id, long usados, long quota) {
        public static Heartbeat parse(String m) {
            String[] c = campos(m, 4);
            if (!HB.equals(c[0])) throw new IllegalArgumentException("Não é HB: " + resumo(m));
            long usados = Long.parseLong(c[2]), quota = Long.parseLong(c[3]);
            if (usados < 0 || quota < 0) throw new IllegalArgumentException("HB com valores negativos.");
            return new Heartbeat(c[1], usados, quota);
        }

        public String formatar() { return String.join(SEP, HB, id, Long.toString(usados), Long.toString(quota)); }
    }

    // A lista de chunks pode vir vazia (réplica nova).
    public record Inventario(String id, List<String> chunkIds) {
        public Inventario { chunkIds = List.copyOf(chunkIds); }

        public static Inventario parse(String m) {
            String[] c = m.split(SEP, -1);
            if (c.length < 2 || c.length > 3 || !INVENTARIO.equals(c[0]) || c[1].isEmpty()) {
                throw new IllegalArgumentException("INVENTARIO mal formado: " + resumo(m));
            }
            List<String> ids = c.length == 2 || c[2].isEmpty() ? List.of()
                    : Arrays.stream(c[2].split(",")).filter(s -> !s.isEmpty()).toList();
            return new Inventario(c[1], ids);
        }

        public String formatar() { return String.join(SEP, INVENTARIO, id, String.join(",", chunkIds)); }
    }

    public record Ack(String id, String chunkId, String sha256) {
        public static Ack parse(String m) {
            String[] c = campos(m, 4);
            if (!ACK.equals(c[0])) throw new IllegalArgumentException("Não é ACK: " + resumo(m));
            return new Ack(c[1], c[2], c[3]);
        }

        public String formatar() { return String.join(SEP, ACK, id, chunkId, sha256); }
    }

    public record Store(String chunkId, String hdrB64, String binB64) {
        public static Store parse(String m) {
            String[] c = campos(m, 4);
            if (!STORE.equals(c[0])) throw new IllegalArgumentException("Não é STORE: " + resumo(m));
            return new Store(c[1], c[2], c[3]);
        }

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
