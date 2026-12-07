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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.java_websocket.WebSocket;
import org.java_websocket.exceptions.WebsocketNotConnectedException;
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
        // Entrega ao líder a mensagem acompanhada pelo ID autenticado da ligação.
        void mensagemParaLider(String idAutenticado, String mensagem);

        // Permite ao ouvinte reagir à autenticação de uma réplica.
        default void replicaLigada(String id) { }

        // Permite ao ouvinte reagir à perda da ligação ativa de uma réplica.
        default void replicaDesligada(String id) { }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<WebSocket, Sessao> sessoes = new ConcurrentHashMap<>();
    private final Map<String, Set<WebSocket>> subscricoes = new ConcurrentHashMap<>();
    private final Map<String, Long> tokens = new ConcurrentHashMap<>();
    private final Map<String, String> chaves = new ConcurrentHashMap<>();
    private final Map<String, WebSocket> ligadas = new ConcurrentHashMap<>();
    private final CountDownLatch pronto = new CountDownLatch(1);
    private final Path ficheiroReplicas;
    private final Eventos eventos;
    private volatile Ouvinte ouvinte = (id, mensagem) -> { };

    // Configura o porto do WebSocket e carrega as chaves públicas das réplicas registadas.
    public PubSubHub(int porto, Path ficheiroReplicas, Eventos eventos) throws IOException {
        super(new InetSocketAddress(porto));
        this.ficheiroReplicas = ficheiroReplicas;
        this.eventos = eventos;
        setReuseAddr(true);
        carregarReplicas();
    }

    // Define quem recebe as mensagens e as notificações de ligação no processo do líder.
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

    // Guarda em replicas.txt os pares ID e chave pública por ordem de ID, com substituição atómica.
    private void gravarReplicas(Map<String, String> estado) throws IOException {
        StringBuilder texto = new StringBuilder();
        new TreeMap<>(estado).forEach((id, chave) -> texto.append(id).append(';').append(chave).append('\n'));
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

    // Confirma que o token ainda consta dos disponíveis e está dentro do prazo.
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
                try {
                    conn.send(mensagem);
                    enviadas++;
                } catch (WebsocketNotConnectedException ignored) {
                    // A ligação pode fechar entre isOpen() e send().
                }
            }
        }
        return enviadas;
    }

    // Verifica se o líder conhece uma chave pública para este ID.
    public boolean registada(String id) {
        return chaves.containsKey(id);
    }

    // Verifica se há uma ligação autenticada ativa para este ID.
    public boolean ligada(String id) {
        return ligadas.containsKey(id);
    }

    // Devolve um conjunto independente de IDs registados, ordenado por ID.
    public Set<String> registadas() {
        return new TreeSet<>(chaves.keySet());
    }

    // /replica-remover: revoga a chave e desliga a réplica, se estiver ligada.
    public synchronized boolean removerReplica(String id) throws IOException {
        if (!chaves.containsKey(id)) return false;
        Map<String, String> estado = new TreeMap<>(chaves);
        estado.remove(id);
        gravarReplicas(estado);
        chaves.remove(id);
        WebSocket conn = ligadas.remove(id);
        if (conn != null) conn.close(1008, "réplica removida");
        eventos.registar("REMOVIDA", id);
        return true;
    }

    // Cria uma sessão ainda sem autenticação para uma nova ligação WebSocket.
    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        sessoes.put(conn, new Sessao());
    }

    // Encaminha a mensagem conforme a fase da sessão e recusa violações do protocolo.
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

    // DEFESA · Onde se autentica a réplica no líder?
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
            synchronized (this) {
                if (!tokenValido(sessao.token)) throw new IllegalArgumentException("token usado ou expirado");
                String atual = chaves.get(sessao.id);
                if (atual != null && !atual.equals(sessao.chavePublicaB64)) {
                    throw new IllegalArgumentException("id " + sessao.id + " já registado com outra chave");
                }
                Map<String, String> estado = new TreeMap<>(chaves);
                estado.put(sessao.id, sessao.chavePublicaB64);
                gravarReplicas(estado);
                chaves.put(sessao.id, sessao.chavePublicaB64);
                tokens.remove(sessao.token);
            }
            eventos.registar("REGISTADA", sessao.id);
        }

        sessao.estado = Estado.AUTENTICADA;
        WebSocket anterior = ligadas.put(sessao.id, conn);
        if (anterior != null && anterior != conn) anterior.close(1000, "nova ligação da mesma réplica");
        eventos.registar("AUTENTICADA", sessao.id);
        conn.send(Wire.REGISTO_OK);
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
            if (ligadas.get(sessao.id) != conn) return;
            String[] resposta = pub.mensagem().split(";", 3);
            if (resposta.length < 2 || !sessao.id.equals(resposta[1])) {
                String evento = Mensagens.ACK.equals(resposta[0]) ? "ACK-REJEITADO" : "ERRO";
                eventos.registar(evento, sessao.id + ";identidade divergente");
                return;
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

    // Remove a sessão e as subscrições e só anuncia a saída se esta ainda era a ligação ativa do ID.
    @Override
    public void onClose(WebSocket conn, int codigo, String razao, boolean remoto) {
        Sessao sessao = sessoes.remove(conn);
        subscricoes.values().forEach(ligacoes -> ligacoes.remove(conn));
        if (sessao != null && sessao.estado == Estado.AUTENTICADA && ligadas.remove(sessao.id, conn)) {
            eventos.registar("DESLIGADA", sessao.id);
            ouvinte.replicaDesligada(sessao.id);
        }
    }

    // Regista no log um erro comunicado pelo servidor WebSocket.
    @Override
    public void onError(WebSocket conn, Exception erro) {
        eventos.registar("ERRO", "hub: " + erro.getMessage());
    }

    // Regista que o hub começou a escutar e indica o porto efetivo.
    // Aguarda o arranque do servidor antes de publicar pedidos de recuperação.
    public boolean aguardarArranque(long millis) throws InterruptedException {
        return pronto.await(millis, TimeUnit.MILLISECONDS);
    }

    // Publica o porto que ficou ativo e permite ao líder continuar o arranque.
    @Override
    public void onStart() {
        eventos.registar("HUB", "à escuta no porto " + getPort());
        pronto.countDown();
    }
}
