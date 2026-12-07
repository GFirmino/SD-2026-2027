# Réplica · E2-04

A réplica é um JVM independente e guarda os ficheiros cifrados da sua quota na pasta `dados-<id>`.

```text
mvn -q package
java -cp target/classes tpf.ReplicaService A ws://192.168.1.50:8765 8388608 TOKEN_A
```

Substitui o endereço pelo IPv4 do líder e o token pelo valor de `/replica-token`. Nos arranques seguintes, mantém a pasta de dados e omite o token. O líder fornece toda a cifra e a réplica tem apenas o seu par de autenticação Ed25519.

Para os ensaios, o protocolo e a distribuição do grupo pelos três computadores, consulta o [README do Sprint 4](../README.md).
