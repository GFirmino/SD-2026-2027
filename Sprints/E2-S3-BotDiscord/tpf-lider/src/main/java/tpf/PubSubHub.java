package tpf;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

/** Hub pub/sub sobre WebSocket, no mesmo processo do LeaderBot. */
public class PubSubHub extends WebSocketServer {

    enum Estado { NOVA, DESAFIADA, AUTENTICADA, RECUSADA }

    // Dados de cada ligação entre o OLA e a PROVA (e depois dela).
    static final class Sessao {
        Estado estado = Estado.NOVA;
        String id;
        String nonceB64;
        String chavePublicaB64;
        String token;
    }

    // Quem recebe, em processo, o que as réplicas publicam em tpf-lider.
    public interface Ouvinte {
        void mensagemParaLider(String idAutenticado, String mensagem);

        default void replicaLigada(String id) { }

        default void replicaDesligada(String id) { }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<WebSocket, Sessao> sessoes = new ConcurrentHashMap<>();
    private final Map<String, Set<WebSocket>> subscricoes = new ConcurrentHashMap<>();
    private final Map<String, Long> tokens = new ConcurrentHashMap<>();
    private final Map<String, String> chaves = new ConcurrentHashMap<>();
    private final Map<String, WebSocket> ligadas = new ConcurrentHashMap<>();
    private final Path ficheiroReplicas;
    private final Eventos eventos;
    private volatile Ouvinte ouvinte = (id, mensagem) -> { };

    public PubSubHub(int porto, Path ficheiroReplicas, Eventos eventos) throws IOException {
        super(new InetSocketAddress(porto));
        this.ficheiroReplicas = ficheiroReplicas;
        this.eventos = eventos;
        setReuseAddr(true);
        carregarReplicas();
    }

    public void setOuvinte(Ouvinte ouvinte) {
        this.ouvinte = ouvinte;
    }

    // replicas.txt tem uma linha id;chavePublicaB64 por réplica registada.
    private void carregarReplicas() throws IOException {
        if (!Files.exists(ficheiroReplicas)) return;
        for (String linha : Files.readAllLines(ficheiroReplicas, StandardCharsets.UTF_8)) {
            if (linha.isBlank()) continue;
            String[] campos = linha.split(";", -1);
            if (campos.length != 2) throw new IOException("Linha inválida em " + ficheiroReplicas + ": " + linha);
            chaves.put(campos[0], campos[1]);
        }
    }

    private synchronized void gravarReplicas() throws IOException {
        StringBuilder texto = new StringBuilder();
        new TreeMap<>(chaves).forEach((id, chave) -> texto.append(id).append(';').append(chave).append('\n'));
        Ficheiros.escreverAtomico(ficheiroReplicas, texto.toString());
    }

    // Token de uso único; só é consumido depois de uma PROVA válida.
    public String gerarToken() {
        byte[] bytes = new byte[18];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        long agora = System.currentTimeMillis();
        tokens.values().removeIf(criado -> agora - criado >= Wire.TOKEN_VALIDADE_MS);
        tokens.put(token, agora);
        eventos.registar("TOKEN", "gerado, válido " + Wire.TOKEN_VALIDADE_MS / 1000 + " s");
        return token;
    }

    private boolean tokenValido(String token) {
        Long criado = tokens.get(token);
        return criado != null && System.currentTimeMillis() - criado < Wire.TOKEN_VALIDADE_MS;
    }

    // Envia só às ligações que subscreveram o tópico; devolve quantas receberam.
    public int publish(String topico, String mensagem) {
        Set<WebSocket> destino = subscricoes.get(topico);
        if (destino == null) return 0;
        int enviadas = 0;
        for (WebSocket conn : destino) {
            if (conn.isOpen()) {
                conn.send(mensagem);
                enviadas++;
            }
        }
        return enviadas;
    }

    public boolean registada(String id) {
        return chaves.containsKey(id);
    }

    public boolean ligada(String id) {
        return ligadas.containsKey(id);
    }

    public Set<String> registadas() {
        return new TreeSet<>(chaves.keySet());
    }

    // /replica-remover: revoga a chave e desliga a réplica, se estiver ligada.
    public boolean removerReplica(String id) throws IOException {
        if (chaves.remove(id) == null) return false;
        gravarReplicas();
        WebSocket conn = ligadas.remove(id);
        if (conn != null) conn.close(1008, "réplica removida");
        eventos.registar("REMOVIDA", id);
        return true;
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        sessoes.put(conn, new Sessao());
    }

    @Override
    public void onMessage(WebSocket conn, String mensagem) {
        Sessao sessao = sessoes.get(conn);
        if (sessao == null) return;
        synchronized (sessao) {
            try {
                switch (sessao.estado) {
                    case NOVA -> tratarOla(conn, sessao, mensagem);
                    case DESAFIADA -> tratarProva(conn, sessao, mensagem);
                    case AUTENTICADA -> tratarAutenticada(conn, sessao, mensagem);
                    case RECUSADA -> { }
                }
            } catch (IllegalArgumentException exception) {
                recusar(conn, sessao, exception.getMessage());
            } catch (IOException exception) {
                recusar(conn, sessao, "falha a gravar " + ficheiroReplicas.getFileName() + ": " + exception.getMessage());
            }
        }
    }

    // NOVA: só aceita OLA; responde com um nonce novo e passa a DESAFIADA.
    private void tratarOla(WebSocket conn, Sessao sessao, String mensagem) {
        if (!Mensagens.OLA.equals(Mensagens.tipo(mensagem))) {
            throw new IllegalArgumentException(Mensagens.tipo(mensagem) + " antes do OLA");
        }
        Mensagens.Ola ola = Mensagens.Ola.parse(mensagem);
        sessao.id = ola.id();
        String registada = chaves.get(ola.id());

        if (ola.primeiroRegisto()) {
            if (registada != null && !registada.equals(ola.chavePublicaB64())) {
                throw new IllegalArgumentException("id " + ola.id() + " já registado com outra chave");
            }
            if (registada == null) {
                if (!tokenValido(ola.token())) throw new IllegalArgumentException("token inválido, usado ou expirado");
                sessao.token = ola.token();
            }
            sessao.chavePublicaB64 = ola.chavePublicaB64();
        } else {
            if (registada == null) throw new IllegalArgumentException("id " + ola.id() + " não registado");
            sessao.chavePublicaB64 = registada;
        }

        byte[] nonce = new byte[32];
        RANDOM.nextBytes(nonce);
        sessao.nonceB64 = Mensagens.b64(nonce);
        sessao.estado = Estado.DESAFIADA;
        conn.send(Mensagens.desafio(sessao.nonceB64));
    }

    // DESAFIADA: só aceita PROVA. O nonce é descartado depois de uma tentativa.
    private void tratarProva(WebSocket conn, Sessao sessao, String mensagem) throws IOException {
        if (!Mensagens.PROVA.equals(Mensagens.tipo(mensagem))) {
            throw new IllegalArgumentException(Mensagens.tipo(mensagem) + " em vez de PROVA");
        }
        Mensagens.Prova prova = Mensagens.Prova.parse(mensagem);
        boolean valida = prova.id().equals(sessao.id) && verificarProva(sessao, prova);
        sessao.nonceB64 = null;
        if (!valida) throw new IllegalArgumentException("PROVA inválida para " + prova.id());

        if (sessao.token != null) {
            Long criado = tokens.remove(sessao.token);
            if (criado == null || System.currentTimeMillis() - criado >= Wire.TOKEN_VALIDADE_MS) {
                throw new IllegalArgumentException("token usado ou expirado");
            }
            synchronized (this) {
                String atual = chaves.putIfAbsent(sessao.id, sessao.chavePublicaB64);
                if (atual != null && !atual.equals(sessao.chavePublicaB64)) {
                    throw new IllegalArgumentException("id " + sessao.id + " já registado com outra chave");
                }
                gravarReplicas();
            }
            eventos.registar("REGISTADA", sessao.id);
        }

        sessao.estado = Estado.AUTENTICADA;
        WebSocket anterior = ligadas.put(sessao.id, conn);
        if (anterior != null && anterior != conn) anterior.close(1000, "nova ligação da mesma réplica");
        eventos.registar("AUTENTICADA", sessao.id);
        ouvinte.replicaLigada(sessao.id);
    }

    // AUTENTICADA: SUB só no próprio tópico e em tpf-ctl; PUB só em tpf-lider.
    private void tratarAutenticada(WebSocket conn, Sessao sessao, String mensagem) {
        String tipo = Mensagens.tipo(mensagem);
        if (Mensagens.SUB.equals(tipo)) {
            String topico = Mensagens.topicoDoSub(mensagem);
            if (!topico.equals(Wire.topicoReplica(sessao.id)) && !topico.equals(Wire.TOPICO_CTL)) {
                throw new IllegalArgumentException("SUB não permitido em " + topico);
            }
            subscricoes.computeIfAbsent(topico, t -> ConcurrentHashMap.newKeySet()).add(conn);
        } else if (Mensagens.PUB.equals(tipo)) {
            Mensagens.Pub pub = Mensagens.Pub.parse(mensagem);
            if (!Wire.TOPICO_LIDER.equals(pub.topico())) {
                throw new IllegalArgumentException("PUB não permitido em " + pub.topico());
            }
            ouvinte.mensagemParaLider(sessao.id, pub.mensagem());
        } else {
            throw new IllegalArgumentException(tipo + " depois da autenticação");
        }
    }

    // Verifica a assinatura Ed25519 de "tpf-registo|" + id + "|" + nonceB64 com a chave desta ligação.
    boolean verificarProva(Sessao sessao, Mensagens.Prova prova) {
        if (sessao.nonceB64 == null || sessao.chavePublicaB64 == null) return false;
        try {
            PublicKey chave = KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(Mensagens.deB64(sessao.chavePublicaB64)));
            Signature verificador = Signature.getInstance("Ed25519");
            verificador.initVerify(chave);
            verificador.update(Mensagens.textoAssinado(prova.id(), sessao.nonceB64).getBytes(StandardCharsets.UTF_8));
            return verificador.verify(Mensagens.deB64(prova.assinaturaB64()));
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            return false;
        }
    }

    // Qualquer mensagem fora de ordem ou não permitida desliga o cliente e regista ERRO.
    // As mensagens que ainda cheguem dessa ligação antes de fechar são ignoradas.
    private void recusar(WebSocket conn, Sessao sessao, String motivo) {
        sessao.estado = Estado.RECUSADA;
        eventos.registar("ERRO", (sessao.id == null ? conn.getRemoteSocketAddress() : sessao.id) + ": " + motivo);
        conn.close(1008, motivo.length() > 100 ? motivo.substring(0, 100) : motivo);
    }

    @Override
    public void onClose(WebSocket conn, int codigo, String razao, boolean remoto) {
        Sessao sessao = sessoes.remove(conn);
        subscricoes.values().forEach(ligacoes -> ligacoes.remove(conn));
        if (sessao != null && sessao.estado == Estado.AUTENTICADA && ligadas.remove(sessao.id, conn)) {
            eventos.registar("DESLIGADA", sessao.id);
            ouvinte.replicaDesligada(sessao.id);
        }
    }

    @Override
    public void onError(WebSocket conn, Exception erro) {
        eventos.registar("ERRO", "hub: " + erro.getMessage());
    }

    @Override
    public void onStart() {
        eventos.registar("HUB", "à escuta no porto " + getPort());
    }
}
