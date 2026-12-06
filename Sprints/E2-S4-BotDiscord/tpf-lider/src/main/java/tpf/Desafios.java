package tpf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class Desafios {
    record Desafio(String chunkId, int inicio, int comprimento, String nonce, String esperado) {
        // Formata uma linha persistida do conjunto de desafios disponíveis.
        String linha() {
            return String.join(";", chunkId, Integer.toString(inicio), Integer.toString(comprimento), nonce, esperado);
        }
    }

    private final Path ficheiro;
    private final SecureRandom aleatorio = new SecureRandom();
    private final Map<String, List<Desafio>> restantes = new LinkedHashMap<>();

    // Restaura apenas os desafios que ainda não foram usados.
    Desafios(Path pasta) throws IOException {
        ficheiro = pasta.resolve("desafios.txt");
        if (!Files.exists(ficheiro)) return;
        try {
            for (String linha : Files.readAllLines(ficheiro)) {
                if (linha.isBlank()) continue;
                String[] c = linha.split(";", -1);
                if (c.length != 5) throw new IllegalArgumentException("cinco campos esperados");
                Desafio desafio = new Desafio(Wire.chunkId(c[0]), Integer.parseInt(c[1]), Integer.parseInt(c[2]),
                        c[3], Wire.chunkId(c[4]));
                restantes.computeIfAbsent(desafio.chunkId(), id -> new ArrayList<>()).add(desafio);
            }
        } catch (IllegalArgumentException exception) {
            throw new IOException("desafios.txt inválido", exception);
        }
    }

    // DEFESA · Onde são pré-calculados os desafios de posse?
    // Calcula os hashes a partir dos bytes cifrados no momento da selagem.
    synchronized void criar(String chunkId, byte[] ciphertext) throws IOException {
        if (restantes.containsKey(chunkId) || ciphertext.length == 0) return;
        List<Desafio> lista = new ArrayList<>();
        int comprimento = Math.min(Wire.DESAFIO_BYTES, ciphertext.length);
        for (int n = 0; n < Wire.DESAFIOS_POR_CHUNK; n++) {
            int inicio = aleatorio.nextInt(ciphertext.length - comprimento + 1);
            byte[] nonce = new byte[32];
            aleatorio.nextBytes(nonce);
            MessageDigest sha = sha256();
            sha.update(nonce);
            sha.update(ciphertext, inicio, comprimento);
            lista.add(new Desafio(chunkId, inicio, comprimento, Mensagens.b64(nonce),
                    HexFormat.of().formatHex(sha.digest())));
        }
        restantes.put(chunkId, lista);
        try {
            gravar();
        } catch (IOException exception) {
            restantes.remove(chunkId);
            throw exception;
        }
    }

    // Consulta se existe uma prova disponível para o chunk.
    synchronized boolean disponivel(String chunkId) {
        return !restantes.getOrDefault(chunkId, List.of()).isEmpty();
    }

    // Consome e persiste a remoção antes de enviar o desafio para a rede.
    synchronized Desafio consumir(String chunkId) throws IOException {
        List<Desafio> lista = restantes.get(chunkId);
        if (lista == null || lista.isEmpty()) return null;
        int posicao = aleatorio.nextInt(lista.size());
        Desafio desafio = lista.remove(posicao);
        try {
            gravar();
            return desafio;
        } catch (IOException exception) {
            lista.add(posicao, desafio);
            throw exception;
        }
    }

    // Persiste o conjunto atual de desafios ainda disponíveis.
    private void gravar() throws IOException {
        StringBuilder texto = new StringBuilder();
        restantes.values().forEach(lista -> lista.forEach(d -> texto.append(d.linha()).append('\n')));
        Ficheiros.escreverAtomico(ficheiro, texto.toString());
    }

    // Cria o digest comum às provas de posse.
    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
