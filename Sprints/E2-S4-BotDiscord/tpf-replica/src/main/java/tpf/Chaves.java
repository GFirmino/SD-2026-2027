package tpf;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.security.spec.*;

/** Par Ed25519 da réplica: privada em PKCS#8 e pública em X.509, só legíveis pelo dono. */
public final class Chaves {
    private static final String ALGORITMO = "Ed25519";
    private static final String PRIVADA = "chave-privada.pk8";
    private static final String PUBLICA = "chave-publica.x509";

    // Impede a criação de instâncias do auxiliar de chaves da réplica.
    private Chaves() { }

    // Lê o par guardado ou, no primeiro arranque, gera um novo e grava-o.
    public static Resultado lerOuCriar(Path pasta) throws IOException, GeneralSecurityException {
        Path priv = pasta.resolve(PRIVADA), pub = pasta.resolve(PUBLICA);
        KeyFactory factory = KeyFactory.getInstance(ALGORITMO);

        if (Files.exists(priv) && Files.exists(pub)) {
            PrivateKey privada = factory.generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(priv)));
            PublicKey publica = factory.generatePublic(new X509EncodedKeySpec(Files.readAllBytes(pub)));
            return new Resultado(new KeyPair(publica, privada), false);
        }
        if (Files.exists(priv) || Files.exists(pub)) {
            throw new IOException("Par de chaves incompleto em " + pasta + ".");
        }

        KeyPair par = KeyPairGenerator.getInstance(ALGORITMO).generateKeyPair();
        Ficheiros.escreverAtomico(pub, par.getPublic().getEncoded());
        Ficheiros.escreverAtomico(priv, par.getPrivate().getEncoded());
        soDono(priv);
        soDono(pub);
        return new Resultado(par, true);
    }

    // Codifica a chave pública que é anunciada ao hub no primeiro registo.
    public static String publicaB64(KeyPair par) {
        return Mensagens.b64(par.getPublic().getEncoded());
    }

    // Em Windows não há permissões POSIX; usa o equivalente básico do File.
    private static void soDono(Path ficheiro) {
        try {
            Files.setPosixFilePermissions(ficheiro, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException exception) {
            var file = ficheiro.toFile();
            file.setReadable(false, false);
            file.setReadable(true, true);
            file.setWritable(false, false);
            file.setWritable(true, true);
        }
    }

    public record Resultado(KeyPair par, boolean criadoAgora) { }
}
