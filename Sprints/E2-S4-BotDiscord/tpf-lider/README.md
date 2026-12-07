# Líder · E2-04

O ponto de entrada com Discord é `tpf.LeaderBot`. Configura `DISCORD_TOKEN` e `DISCORD_GUILD_ID` numa cópia local de [LeaderBot.run.xml.example](config/LeaderBot.run.xml.example) e arranca com a pasta de trabalho deste módulo. Os parâmetros do hub e da reconciliação ficam em `Wire`.

- `mvn test` valida a base e os cenários unitários do Sprint 4.
- `tpf.ArquivoCheck` lê dados de ensaios e produz seis secções de análise.
- `tpf.LaboratorioE204`, em `target/test-classes`, corre ensaios com processos de réplica sem Discord.

Para executar nos três computadores, recuperar um líder ou defender o código, segue o [README do Sprint 4](../README.md). O [README do E2-03](../../E2-S3-BotDiscord/tpf-lider/README.md) conserva os detalhes históricos dos formatos e das experiências anteriores.
