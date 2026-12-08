# Carteira — guia para agentes de IA

Lê isto antes de mexer no código: diz onde está cada coisa, como se testa e o que não se pode partir. O `AGENTS.md` é
uma ligação para este ficheiro. O histórico de versões e as decisões estão em `docs/estado-atual.md`; as funcionalidades
explicadas ao utilizador, no `README.md`. Mantém este ficheiro atualizado quando mudares a estrutura ou as regras.

## Resumo

- App Android de finanças pessoais (Kotlin, Jetpack Compose, Room), em **português de Portugal**, valores em euros.
  Os dados ficam no telemóvel; não há contas de utilizador nem sincronização entre telemóveis.
- Separadores: **Movimentos**, **Orçamentos** (mensais, com tipos Pagar/Débito/Variável, fecho e arquivo), **Fundos**
  (contas virtuais com envios entre si, ao estilo do DebtMate) e **Contas** (saldos e ligação ao banco).
- Os movimentos chegam pela **ligação ao banco** (Enable Banking, PSD2, só leitura) ou por **extratos CSV**.
- Extras: classificação de movimentos por outra pessoa (página web + Worker), espelho dos fundos no DebtMate,
  relatórios PDF, partilha por WhatsApp, cópia de segurança de todos os dados e cópia + resumo semanais por e-mail.
- Duas versões do mesmo código (*product flavors*): **principal** (`pt.jokasman.carteira`, a do dono) e
  **independente** (`pt.jokasman.carteira.independente`, para outras pessoas; banco sempre pela aplicação Enable
  Banking da própria pessoa).
- Versão atual: `versionName`/`versionCode` em `app/build.gradle.kts` (1.20.1 / 49). Base de dados Room v17.

## Mapa dos ficheiros

App em `app/src/main/java/pt/carteira/app/` (pacote `pt.carteira.app`):

| Ficheiro | Linhas | O que faz |
|---|---|---|
| `MainActivity.kt` | ~2600 | Quase toda a app: `FinanceModel` (ViewModel: movimentos, orçamentos, CSV, classificação, `prepareBankSync`/`applyBankSync`), `MainActivity` (recebe o regresso do banco), `CarteiraApp` (navegação, menu ⋮ por ecrã, cópia de segurança) e todos os ecrãs e diálogos, exceto os dos Fundos (`TransactionsPage`, `BudgetsPage`, `BankDialog`, `TransactionDialog`, ...). |
| `FinanceDb.kt` | ~375 | Entidades Room (`accounts`, `transactions`, `budgets`, `budget_periods`, `budget_rules`, `budget_closures`, `budget_keywords`, `categories` e tabelas dos fundos), `FinanceDao`, migrações 1→17, `FinanceDb.NAME`/`VERSION`. |
| `Budgets.kt` | 44 | Cálculos de saldos e orçamentos (BigDecimal, ao cêntimo). Sem interface: testado. |
| `BankImportMatch.kt` | ~120 | Chaves dos movimentos do banco (`bankImportKeys`, formato fixo), identidade sem o uid da sessão (`importIdentity`), chave das partes de um movimento dividido (`splitPartKey`) e deteção de repetidos e pendentes confirmados (`planBankImport`). Testado. |
| `BankSync.kt` | ~215 | Banco: interface `BankService` e escolha do modo (`bankService`, `bankUsesDirect`), modo **servidor** (chamadas ao Worker com o token do telemóvel cifrado no Keystore), ligações conta↔banco nas preferências, `completeBankReturn`. |
| `EnableBanking.kt` | ~210 | Modo **direto** sem Android (testado): JWT RS256, pedidos e leitura das respostas da Enable Banking, conversão dos movimentos (mesmas regras do Worker), sessões. `DIRECT_REDIRECT_URL`. |
| `DirectBank.kt` | ~185 | Modo direto com Android: chave RSA no Android Keystore, certificado, pedidos HTTP, sessões e pedido por concluir nas preferências. |
| `ExternalLinks.kt` | ~50 | Leitura dos links que chegam de fora (testado): regresso do banco `<applicationId>://banco?state=…&code=…` e código do espelho no DebtMate. |
| `BankCsvImport.kt` | ~215 | Leitura de extratos CSV (codificações, colunas, datas, valores). Testado. |
| `MovementClassification.kt` | ~375 | Pedidos e respostas JSON da classificação partilhada (validação, importação). Testado. |
| `Sharing.kt` | ~360 | Texto e PDF para partilhar movimentos e orçamentos (WhatsApp, `FileProvider`). |
| `CompareReport.kt` | ~245 | PDF para comparar os orçamentos de dois meses. |
| `Funds.kt`, `FundsImport.kt` | ~250, ~200 | Fundos: entidades, saldos, modo simplificado, histórico; importação de um grupo do DebtMate. Testados. |
| `FundsModel.kt`, `FundsUi.kt` | ~175, ~750 | ViewModel e ecrãs dos Fundos (incluindo o diálogo do espelho). |
| `MirrorSync.kt` | ~160 | Espelho no DebtMate: envia um resumo dos fundos e orçamentos para o servidor do DebtMate. |
| `Backup.kt`, `BackupFormat.kt` | ~110, ~35 | Cópia de segurança: exportar/restaurar o ficheiro da base de dados; validação do ficheiro e nomes/limpeza das cópias semanais (testados). |
| `WeeklySummary.kt` | ~190 | Texto do resumo semanal (orçamentos, saldos dos fundos, movimentos novos desde o último, `SummaryState`) e `nextWeeklyRun`. Testado. |
| `WeeklyBackup.kt`, `WeeklyBackupUi.kt` | ~210, ~100 | Tarefa de segunda-feira às 8:00 (WorkManager, `WeeklyWorker`, que marca a seguinte), cópia na pasta escolhida (SAF), notificação, abrir o e-mail (`ACTION_SEND` + seletor `mailto:`); diálogo das definições. |

Outros:

| Caminho | O que é |
|---|---|
| `app/src/test/java/pt/carteira/app/` | Testes JUnit 4 na JVM (com `org.json` real): Funds, DebtMateImport, BankCsvImport, ClassificationJson, Budgets, ExternalLinks, EnableBanking, BackupFormat, WeeklySummary, BankImportMatch. |
| `app/src/main/AndroidManifest.xml`, `res/xml/` | Atividade `singleTask` com o esquema `${applicationId}://banco` (e a ação `RESUMO_SEMANAL` da notificação); `FileProvider`; regras de cópia (as preferências `carteira_prefs` ficam fora). |
| `cloudflare/classification-api/` | Cloudflare Worker + D1: API da classificação (`src/index.js`) e do banco em modo servidor (`src/bank.js`). Testes `node --test` em `test/`. Tem o seu `README.md`. Também serve `docs/` como *assets*. |
| `docs/` (GitHub Pages, `https://jokasman.github.io/carteira/`) | `classificacao/` (página da classificação), `ligacao-banco/` (página estática de regresso do banco no modo direto), `privacidade.html`/`termos.html` (usadas no registo na Enable Banking), `estado-atual.md`, `versao-independente.md` (guia de instalação para outra pessoa). |
| `.github/workflows/` | `tests.yml` (cada push), `build-apk.yml` (APKs e releases), `deploy-worker.yml` (Worker), `enable-banking-keys.yml` (chave do Worker, manual). |

## Ligação ao banco (o mais sensível)

- **Modo servidor** (principal, por omissão): a app → Worker → Enable Banking, com a aplicação Enable Banking do dono.
  A chave privada só existe como secret do Worker (`ENABLE_BANKING_PRIVATE_KEY`). O telemóvel identifica-se com um
  token aleatório (o Worker guarda só o hash). O banco volta a `/banco/callback` do Worker, que **não** troca o código:
  devolve-o à app, que o envia com o seu token (`/api/bank/finish`). Só o telemóvel que começou conclui a ligação.
- **Modo direto** (independente sempre; principal se configurado): a app → Enable Banking, com a aplicação Enable
  Banking da própria pessoa e a chave no Keystore. O banco volta à página estática `docs/ligacao-banco/`; o prefixo do
  `state` (`p-` principal, `i-` independente) escolhe o esquema da app. A app só aceita o `state` que ela própria
  começou há menos de 1 hora, uma vez.
- As ligações conta↔banco são por modo (`bank_link_<id>` e `bank_direct_link_<id>` em `carteira_prefs`).
- A sincronização mostra sempre uma pré-visualização antes de gravar; os repetidos detetam-se por `importKey`
  (`eb:<uid>:<resumo>` lançados, `ebp:` pendentes, que são confirmados no mesmo registo) em `BankImportMatch.kt`.
  O `uid` muda quando se volta a ligar o banco: compara-se a identidade (sem o uid). **Não mudar o formato das chaves**
  (os movimentos já importados voltariam a entrar). Ao dividir um movimento, as outras partes têm de ficar com
  `splitPartKey(chave)` (mesma identidade + `#…`), senão a sincronização volta a importar o original.

## Regras (não partir)

- **Nunca mudar os `applicationId`** nem a chave de assinatura (secrets `CARTEIRA_KEYSTORE_BASE64`/`_PASSWORD`;
  certificado SHA-256 `43af88f1…f83e`): o Android deixaria de instalar por cima e os dados perdiam-se.
- **Versão independente: nunca chamar o servidor do banco** (`BuildConfig.INDEPENDENTE` → `bankUsesDirect` é sempre
  verdadeiro). Não acrescentar envios automáticos de dados para servidores do dono.
- **Base de dados**: ao mudar entidades, subir `FinanceDb.VERSION` e acrescentar a migração em `addMigrations`. Nunca
  `fallbackToDestructiveMigration`. As cópias de segurança antigas são migradas ao restaurar.
- **Página `docs/ligacao-banco/`**: a CSP só deixa correr o script com o hash `sha256-…`. Se mudares o script,
  recalcula o hash (SHA-256 em base64 do texto exato entre `<script>` e `</script>`), senão a página deixa de funcionar.
- **Lógica nova sem Android vai para ficheiros sem `android.*`** (como `Budgets.kt`, `EnableBanking.kt`), com testes.
  Valores em dinheiro com `BigDecimal`/cêntimos, nunca somas diretas de `Double`.
- **Segredos**: nunca no repositório (chaves, palavras-passe, `.env`, `*.jks`/`*.p12`). Nunca registar tokens nos logs.
  O token do telemóvel, o código do espelho e a chave do modo direto ficam no Keystore ou cifrados com ele.
- **Worker**: limites diários por rota (`BANK_RATE_LIMITS`); as tabelas do banco são criadas pelo próprio Worker
  (`ensureSchema`), porque o token do deploy não aplica migrações D1.
- **Resumo semanal**: nunca enviar por servidor; a app só abre a aplicação de e-mail do telemóvel. O endereço é escrito
  pela pessoa no ecrã (nunca no código).
- Ao mudar ficheiros da app, sobe `versionName` e `versionCode` em `app/build.gradle.kts`.

## Testes e compilação

```bash
gradle testPrincipalDebugUnitTest testIndependenteDebugUnitTest   # app, as duas versões (precisa do Android SDK)
cd cloudflare/classification-api && npm test                       # Worker (Node 22, sem dependências)
```

- Sem Android SDK (por exemplo, numa sessão na nuvem): os ficheiros sem `android.*` e os testes podem ser compilados
  num projeto Kotlin/JVM à parte com `org.json` (e *stubs* mínimos de `android.content.Context` e das anotações Room,
  ou extraindo as entidades). O resto (Keystore, rede, Compose) só o CI verifica: faz push para um branch e espera pelo
  workflow **Testes**, que compila e testa as duas versões.
- Nada testa a interface, o Keystore ou a Enable Banking real: dizer sempre ao utilizador o que ficou por testar num
  telemóvel.
- APKs: o workflow **Build Android APK** gera `Carteira.apk` e `Carteira-independente.apk`. No `main` publica a release
  `vX.Y.Z` (links fixos `releases/latest/download/Carteira.apk` e `…/Carteira-independente.apk`); com execução manual
  noutro branch, a pré-release `teste`. Os merges para `main` também publicam o Worker e o GitHub Pages.

## Convenções

- Textos da app, comentários, commits e documentação em português de Portugal (ecrã, telemóvel, ficheiro, guardar).
- Código Compose compacto, no estilo dos ficheiros existentes; não reformatar ficheiros inteiros.
- Commits pequenos e descritivos; PR para `main` com resumo, riscos e o que foi ou não verificado (e merge: ver a regra abaixo).
- APKs nunca entram no Git. Regra do utilizador: guardar APKs novos em **Ambiente de Trabalho/Carteira APKs**.
- **Regra do utilizador: no fim de cada alteração, fazer sempre o PR para `main`, o merge (depois de o CI passar) e
  enviar os links dos APKs finais da release (`Carteira.apk` e `Carteira-independente.apk`), sem perguntar.**
- Privacidade primeiro: sem analytics nem serviços de terceiros além da Enable Banking, Cloudflare e GitHub Pages.
