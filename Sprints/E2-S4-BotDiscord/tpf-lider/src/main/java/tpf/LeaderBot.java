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
    private final RedeReplicas rede;
    private final ExecutorService writes = Executors.newSingleThreadExecutor();
    private final AtomicBoolean closed = new AtomicBoolean();
    private JDA session;

    // Encaminha os comandos para o armazenamento já aberto e a rede já recuperada.
    private LeaderBot(long guildId, RedeReplicas rede) {
        this.guildId = guildId;
        this.rede = rede;
        this.commandHandler = new CommandHandler(guildId, rede.store(), writes, rede.hub,
                rede.registo, rede.catalogo, rede.recovery, rede.reconciler);
        this.archiveMessageHandler = new ArchiveMessageHandler(guildId, rede.store(), writes);
    }

    // DEFESA · Onde é iniciado o líder?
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
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            System.err.println("Arranque do líder interrompido.");
        } catch (IOException exception) {
            System.err.println("Não foi possível abrir ou recuperar o armazenamento: " + exception.getMessage());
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
    private static void startConnection(String token, long guildId) throws IOException, InterruptedException {
        RedeReplicas rede = RedeReplicas.abrir(Wire.DATA_DIR, Wire.PORTO);
        System.out.println("A ligar ao Discord...");
        LeaderBot bot = new LeaderBot(guildId, rede);
        try {
            bot.session = JDABuilder.createLight(token, GatewayIntent.GUILD_MESSAGES, GatewayIntent.MESSAGE_CONTENT)
                    .addEventListeners(bot)
                    .build();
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

    // Fecha a sessão do Discord e os serviços locais uma única vez, mesmo com chamadas concorrentes.
    private void close() {
        if (!closed.compareAndSet(false, true)) return;
        commandHandler.close();
        writes.shutdown();
        try {
            if (!writes.awaitTermination(10, TimeUnit.SECONDS)) writes.shutdownNow();
        } catch (InterruptedException exception) {
            writes.shutdownNow();
            Thread.currentThread().interrupt();
        }
        rede.close();
        if (session != null) session.shutdown();
    }
}
