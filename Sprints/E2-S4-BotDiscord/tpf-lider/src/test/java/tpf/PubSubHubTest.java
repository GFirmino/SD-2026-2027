package tpf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.*;
import static org.junit.jupiter.api.Assertions.*;

class PubSubHubTest {
    @TempDir Path directory;

    // Gera uma assinatura Ed25519 de teste com a chave privada e o texto indicados.
    private static String assinar(PrivateKey chave, String texto) throws Exception {
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(chave);
        s.update(texto.getBytes(StandardCharsets.UTF_8));
        return Mensagens.b64(s.sign());
    }

    // Confirma que uma prova só é válida com a chave, o ID e o nonce correspondentes à sessão.
    @Test
    void provaSoValeComAChaveONonceEOIdDaSessao() throws Exception {
        PubSubHub hub = new PubSubHub(0, directory.resolve("replicas.txt"), new Eventos(directory.resolve("e.txt")));
        KeyPair par = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        KeyPair outro = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();

        PubSubHub.Sessao sessao = new PubSubHub.Sessao();
        sessao.id = "r1";
        sessao.nonceB64 = Mensagens.b64(new byte[32]);
        sessao.chavePublicaB64 = Mensagens.b64(par.getPublic().getEncoded());

        String texto = Mensagens.textoAssinado("r1", sessao.nonceB64);
        assertTrue(hub.verificarProva(sessao, new Mensagens.Prova("r1", assinar(par.getPrivate(), texto))));
        assertFalse(hub.verificarProva(sessao, new Mensagens.Prova("r1", assinar(outro.getPrivate(), texto))));
        assertFalse(hub.verificarProva(sessao, new Mensagens.Prova("r1",
                assinar(par.getPrivate(), Mensagens.textoAssinado("r2", sessao.nonceB64)))));

        String nonceAntigo = sessao.nonceB64;
        sessao.nonceB64 = Mensagens.b64(new byte[] {1, 2, 3});
        assertFalse(hub.verificarProva(sessao, new Mensagens.Prova("r1",
                assinar(par.getPrivate(), Mensagens.textoAssinado("r1", nonceAntigo)))));
    }

    // Confirma que dois pedidos de registo consecutivos geram tokens diferentes.
    @Test
    void tokensSaoDiferentes() throws Exception {
        PubSubHub hub = new PubSubHub(0, directory.resolve("replicas.txt"), new Eventos(directory.resolve("e.txt")));
        assertNotEquals(hub.gerarToken(), hub.gerarToken());
    }
}
