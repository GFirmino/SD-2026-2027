package tpf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Base64;

/** O conteúdo e os metadados são copiados para não mudar depois da cifra. */
public final class Sealed {
    private final String id;
    private final int keyVersion;
    private final byte[] salt, nonce, ciphertext;

    // Valida o identificador e copia os arrays para proteger o conteúdo e os metadados da cifra.
    public Sealed(String id, int keyVersion, byte[] salt, byte[] nonce, byte[] ciphertext) {
        if (!id.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("chunkId inválido.");
        this.id = id;
        this.keyVersion = keyVersion;
        this.salt = salt.clone();
        this.nonce = nonce.clone();
        this.ciphertext = ciphertext.clone();
    }

    // Devolve o ID que identifica o par de ficheiros .hdr e .bin.
    public String id() { return id; }

    // Devolve a versão usada para interpretar os parâmetros criptográficos.
    public int keyVersion() { return keyVersion; }

    // Devolve uma cópia do salt usado na derivação da chave.
    public byte[] salt() { return salt.clone(); }

    // Devolve uma cópia do nonce usado no AES-GCM.
    public byte[] nonce() { return nonce.clone(); }

    // Devolve uma cópia do texto cifrado com a tag de autenticação.
    public byte[] ciphertext() { return ciphertext.clone(); }

    // Devolve o tamanho do binário cifrado para o cálculo de quota.
    public int size() { return ciphertext.length; }

    // Publica o .hdr antes do .bin, para que um binário visível já tenha cabeçalho no destino.
    public void save(Path directory) throws IOException {
        Files.createDirectories(directory);
        String header = keyVersion + ";" + Base64.getEncoder().encodeToString(salt) + ";"
                + Base64.getEncoder().encodeToString(nonce) + "\n";
        Ficheiros.escreverAtomico(directory.resolve(id + ".hdr"), header);
        Ficheiros.escreverAtomico(directory.resolve(id + ".bin"), ciphertext);
    }

    // Lê o cabeçalho e o binário pelo ID e reconstrói o objeto que ChunkCrypto pode verificar.
    public static Sealed load(Path directory, String id) throws IOException {
        if (!id.matches("[0-9a-f]{64}")) throw new IOException("chunkId inválido.");
        String[] fields = Files.readString(directory.resolve(id + ".hdr"), StandardCharsets.UTF_8).strip().split(";", -1);
        if (fields.length != 3) throw new IOException("Cabeçalho .hdr inválido.");
        try {
            return new Sealed(id, Integer.parseInt(fields[0]), Base64.getDecoder().decode(fields[1]),
                    Base64.getDecoder().decode(fields[2]), Files.readAllBytes(directory.resolve(id + ".bin")));
        } catch (IllegalArgumentException exception) {
            throw new IOException("Cabeçalho .hdr inválido.", exception);
        }
    }
}
