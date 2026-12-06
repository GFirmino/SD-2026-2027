package tpf;

import java.io.IOException;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.ShutdownEvent;
import net.dv8tion.jda.api.exceptions.InvalidTokenException;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.requests.GatewayIntent;

public class LeaderBot extends ListenerAdapter {

    private final long guildId;
    private final CommandHandler commandHandler;
    private final ArchiveMessageHandler archiveMessageHandler;
    private final LeaderStore store;
    private final ExecutorService writes = Executors.newSingleThreadExecutor();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Eventos eventos;
    private final ReplicaRegistry registry;
    private final Catalog catalog;
    private final PubSubHub hub;
    private final EscritaReplicada escrita;
    private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "estado-replicas");
        thread.setDaemon(true);
        return thread;
    });
    private JDA session;

    // Mantém o registo e o tratamento limitados ao servidor de teste.
    private LeaderBot(long guildId, LeaderStore store) throws IOException {
        this.guildId               = guildId;
        this.store                 = store;
        this.eventos               = new Eventos(Wire.DATA_DIR.resolve("eventos-lider.txt"));
        this.registry              = new ReplicaRegistry(eventos);
        this.catalog               = new Catalog(Wire.DATA_DIR.resolve(Wire.FICHEIRO_CATALOGO));
        this.hub                   = new PubSubHub(Wire.PORTO, Wire.DATA_DIR.resolve(Wire.FICHEIRO_REPLICAS), eventos);
        this.escrita               = new EscritaReplicada(registry, catalog, hub, eventos);
        this.commandHandler        = new CommandHandler(guildId, store, writes, hub, registry, catalog);
        this.archiveMessageHandler = new ArchiveMessageHandler(guildId, store, writes);
    }

    // Arranca o hub, o temporizador dos estados e liga a selagem ao caminho de escrita replicada.
    private void startReplication() {
        hub.setOuvinte(this::fromReplica);
        hub.start();
        heartbeats.scheduleAtFixedRate(() -> registry.atualizarEstados(System.currentTimeMillis()),
                Wire.PERIODO_HB_MS / 2, Wire.PERIODO_HB_MS / 2, TimeUnit.MILLISECONDS);
        for (LeaderStore.InfoSelado chunk : store.aoSelar(escrita::onSelado)) {
            if (!catalog.contem(chunk.chunkId())) escrita.onSelado(chunk);
        }
    }

    // Mensagens publicadas em tpf-lider, já com o id autenticado da ligação que as enviou.
    private void fromReplica(String id, String message) {
        try {
            switch (Mensagens.tipo(message)) {
                case Mensagens.HB -> {
                    Mensagens.Heartbeat hb = Mensagens.Heartbeat.parse(message);
                    if (hb.id().equals(id)) registry.onHeartbeat(hb);
                    else eventos.registar("ERRO", "HB de " + hb.id() + " na ligação de " + id);
                }
                case Mensagens.INVENTARIO -> {
                    Mensagens.Inventario inventario = Mensagens.Inventario.parse(message);
                    eventos.registar("INVENTARIO", id + " " + inventario.chunkIds().size() + " chunks");
                }
                case Mensagens.ACK -> escrita.onAck(id, Mensagens.Ack.parse(message));
                default -> eventos.registar("ERRO", "mensagem desconhecida de " + id + ": " + Mensagens.resumo(message));
            }
        } catch (IllegalArgumentException exception) {
            eventos.registar("ERRO", "mensagem inválida de " + id + ": " + exception.getMessage());
        }
    }

    // Ponto de entrada: carrega a configuração e inicia a ligação.
    public static void main(String[] args) {
        String token;
        long guildId;

        try {
            token = readRequiredEnv("DISCORD_TOKEN");
            guildId = readGuildId();
        } catch (IllegalStateException exception) {
            System.err.println(exception.getMessage());
            return;
        }

        try {
            startConnection(token, guildId);
        } catch (InvalidTokenException exception) {
            System.err.println("Token inválido. Usa o token da secção Bot do Developer Portal.");
        } catch (IllegalArgumentException exception) {
            System.err.println("Configuração inválida. Verifica o token e os intents do bot.");
        } catch (IOException exception) {
            System.err.println("Não foi possível abrir o armazenamento: " + exception.getMessage());
        }
    }

    // Lê uma configuração obrigatória sem mostrar o seu valor na consola.
    private static String readRequiredEnv(String name) {
        String value = System.getenv(name);

        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Falta configurar a variável de ambiente " + name + ".");
        }

        return value.strip();
    }

    // O ID identifica o servidor, independentemente do nome que lhe deres.
    private static long readGuildId() {
        String value = readRequiredEnv("DISCORD_GUILD_ID");
        try {
            long id = Long.parseLong(value);
            if (id > 0) {
                return id;
            }
        } catch (NumberFormatException exception) {
            // A mensagem abaixo também cobre um ID que contenha letras.
        }
        throw new IllegalStateException("DISCORD_GUILD_ID deve conter o ID numérico do servidor.");
    }

    // Configura o JDA e associa esta classe aos eventos enviados pelo Discord.
    private static void startConnection(String token, long guildId) throws IOException {
        System.out.println("A ligar ao Discord...");
        LeaderBot bot = new LeaderBot(guildId, new LeaderStore(Wire.DATA_DIR));
        try {
            bot.session = JDABuilder.createLight(
            token,
            GatewayIntent.GUILD_MESSAGES, // Eventos de mensagens nos servidores.
            GatewayIntent.MESSAGE_CONTENT // Conteúdo das mensagens; ativar também no Portal.
        )
        .addEventListeners(bot)
        .build();
            bot.startReplication();
            Runtime.getRuntime().addShutdownHook(new Thread(bot::close, "fecho-lider"));
        } catch (RuntimeException exception) {
            bot.close();
            throw exception;
        }
        // A ligação é assíncrona: a confirmação chega através de onReady.
    }

    // O JDA chama este método quando a sessão está pronta a receber eventos.
    @Override
    public void onReady(ReadyEvent event) {
        var jda = event.getJDA();

        System.out.println("Bot online: " + jda.getSelfUser().getName());
        System.out.println("Servidores disponíveis: " + jda.getGuilds().size());

        var guild = jda.getGuildById(guildId);
        if (guild == null) {
            System.err.println("Servidor não encontrado. Verifica DISCORD_GUILD_ID e o convite do bot.");
            return;
        }

        registerCommands(guild);
    }

    // Envia as definições para o Discord uma vez, quando o bot fica pronto.
    private void registerCommands(Guild guild) {
        guild.updateCommands()
            .addCommands(CommandDefinitions.createAll())
            .queue(
                commands -> System.out.println(
                        commands.size() + " comandos registados em " + guild.getName() + "."
                ),
                error -> System.err.println("Não foi possível registar os comandos. Verifica o convite com " + "bot e applications.commands. Erro: " + error.getClass().getSimpleName())
            );
    }

    // Encaminha os pedidos para a classe responsável pelos comandos.
    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        commandHandler.handle(event);
    }

    // Encaminha mensagens normais; os slash commands têm um evento próprio.
    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        archiveMessageHandler.handle(event);
    }

    // Explica falhas de autenticação ou intents quando a sessão termina.
    @Override
    public void onShutdown(ShutdownEvent event) {
        switch (event.getCode()) {
            case 4004 -> System.err.println("O Discord recusou o token. Verifica DISCORD_TOKEN.");
            case 4014 -> System.err.println("O Discord recusou um intent. Ativa Message Content Intent na secção Bot do Portal.");
            default -> System.out.println("Ligação ao Discord encerrada. Código: " + event.getCode());
        }
        close();
    }

    private void close() {
        if (!closed.compareAndSet(false, true)) return;
        commandHandler.close();
        heartbeats.shutdownNow();
        escrita.close();
        try { hub.stop(1000); }
        catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
        writes.shutdown();
        try {
            if (!writes.awaitTermination(10, TimeUnit.SECONDS)) writes.shutdownNow();
        } catch (InterruptedException exception) {
            writes.shutdownNow();
            Thread.currentThread().interrupt();
        }
        try { store.close(); }
        catch (IOException exception) { System.err.println("Falha ao fechar o arquivo: " + exception.getMessage()); }
        if (session != null) session.shutdown();
    }
}
