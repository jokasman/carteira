# Estado atual da Carteira

Atualizado em 21 de dezembro de 2026. Última versão publicada: **1.20.1** (versionCode 49), na release `v1.20.1`. No código: **1.20.2** (versionCode 50), com a borda verde nos movimentos a importar que já têm orçamento; é publicada quando chegar ao `main`.

## Repositório e publicação

- Repositório: `jokasman/carteira`; branch de produção: `main`.
- GitHub Pages está ativo a partir de `main` e `/docs`: https://jokasman.github.io/carteira/classificacao/.
- A página estática vive em `docs/classificacao/index.html`.
- As ligações antigas com pedidos/respostas embutidos são mantidas em `docs/classificacao/legacy.html` para não interromper classificações já partilhadas.
- `docs/privacidade.html` e `docs/termos.html` são as páginas públicas usadas no registo da aplicação na Enable Banking.
- `docs/ligacao-banco/index.html` é a página de regresso do banco na ligação direta (estática, sem recursos externos, com CSP que só deixa correr o próprio script, identificado pelo hash). Se o script mudar, atualizar o hash `sha256-…` na CSP.
- `docs/versao-independente.md` é o guia para instalar a versão independente no telemóvel de outra pessoa.

## O que mudou desde a 1.2.5

- 1.3.x: fecho mensal de orçamentos, arquivo a partir de um mês, filtros e ordenação nos Orçamentos e nos Movimentos.
- 1.4.0: palavras-chave por orçamento para atribuição automática (base de dados v12).
- 1.5.0: três separadores, abrindo nos Orçamentos; a conta em vigor filtra movimentos e orçamentos.
- 1.6.0–1.6.3: **ligação ao banco via Enable Banking**, por conta, com deteção de duplicados, movimentos pendentes confirmados no mesmo registo e tolerância a mudanças da data de lançamento.
- 1.7.0: APK de release (não depurável); token do dispositivo cifrado com o Android Keystore e excluído das cópias de segurança; desligar do banco revoga o consentimento.
- 1.8.0: pré-visualização da sincronização, com os orçamentos sugeridos, antes de importar.
- 1.9.x–1.10.0: partilha de movimentos por WhatsApp, relatório PDF dos orçamentos e primeira versão dos Fundos.
- 1.11.0–1.12.1: Fundos ao estilo do DebtMate (grupos, modo simplificado, histórico); desde a 1.12.0 só há envios entre fundos.
- 1.13.0: espelho no DebtMate (só consulta).
- 1.14.0: movimentos tratados.
- 1.15.x: tipos de orçamento (Pagar, Débito, Variável) com cor por tipo.
- 1.16.0–1.17.1: cabeçalhos compactos e menu ⋮ em todos os ecrãs.
- 1.18.0: relatório PDF para comparar dois meses.
- 1.18.1: sem mudanças visíveis; cálculos de saldos e orçamentos em `Budgets.kt`, testes automáticos e recusa de pedidos de classificação com `requestId` vazio.
- 1.18.2: a ligação ao banco termina com o botão **Voltar à Carteira** e só fica concluída no telemóvel que a começou; o espelho no DebtMate mostra o servidor e pede confirmação antes de ligar.
- 1.19.0: **ligação direta** à Enable Banking com uma aplicação Enable Banking própria (chave no Android Keystore, sem o Worker); **versão independente** (`Carteira-independente.apk`, `pt.jokasman.carteira.independente`) para outras pessoas, que usa sempre a ligação direta; **cópia de segurança** de todos os dados (guardar e restaurar). A base de dados não mudou (v17).
- 1.20.0: **cópia e resumo semanais** (`WeeklyBackup.kt`, `WeeklyBackupUi.kt`, `WeeklySummary.kt`): à segunda-feira por volta das 8:00 (WorkManager), cópia automática de todos os dados numa pasta escolhida (ficam as últimas 8) e notificação que abre o e-mail com o resumo (orçamentos previsto/usado, saldo dos fundos, movimentos dos orçamentos e dos fundos desde o último resumo). Sem servidor, nas duas versões. A base de dados não mudou (v17).
- 1.20.1: **movimentos do banco importados em dobro** depois de dividir um movimento ou de voltar a ligar o banco. A chave de cada movimento tem o identificador da conta na sessão da Enable Banking, que muda quando se volta a ligar o banco; nesse caso só o valor servia para reconhecer o movimento, e um movimento dividido já não tinha o mesmo valor. Agora (`BankImportMatch.kt`, testado): os repetidos comparam-se pela chave sem esse identificador; as partes de um movimento dividido ficam com a mesma chave e um sufixo `#…` e conta a soma delas; um pendente dividido é confirmado em todas as partes (também pelo id do banco, mesmo que o valor mude); os pendentes de ligações antigas também são confirmados; os movimentos já gravados comparam-se desde o mais antigo que o banco devolver. Os repetidos que já foram importados têm de ser apagados à mão.
- 1.20.2: na pré-visualização da sincronização com o banco, as despesas marcadas para importar que já têm orçamento (sugerido ou escolhido ali) aparecem com uma borda verde grossa.

## Fluxo de classificação e liquidação

1. Em **Movimentos**, o utilizador mantém um movimento premido e escolhe explicitamente os restantes.
2. O pedido de partilha só inclui movimentos selecionados e elegíveis. Para classificar uma despesa, inclui as opções de orçamento disponíveis no mês dessa despesa.
3. Para alterar uma liquidação existente, é necessário selecionar a receita e todas as despesas que já lhe estão associadas.
4. A app abre o seletor de ficheiros do Android para guardar o pedido JSON no dispositivo e depois abre a página de classificação no GitHub Pages. O remetente carrega o JSON na página; esta envia-o à API Worker e gera um link curto.
5. O destinatário abre o link e decide os orçamentos/liquidações. Também pode dividir uma despesa ativa em duas partes, atribuir nome, valor e orçamento opcional a cada parte. Não precisa de descarregar ou carregar ficheiros nem de instalar a app.
6. A soma das partes da despesa tem de ser exatamente igual ao movimento original. Cada parte sem orçamento aparece separadamente na lista de liquidação; as partes com orçamento ficam fora dessa lista. É possível guardar só a divisão. A igualdade exata das liquidações continua a ser validada em cêntimos.
7. O destinatário avisa o remetente quando termina. O remetente abre o mesmo link, descarrega o JSON e, na app, abre **Movimentos → Resposta**, revê as partes e toca em **Aplicar decisões**. A Carteira guarda cada parte como um movimento independente, com o orçamento e a liquidação que lhe correspondem; esses movimentos podem voltar a ser divididos na app.

## Limites de privacidade da classificação

- O pedido é limitado aos movimentos escolhidos pelo utilizador; não exporta a base de dados, contas bancárias ou notas.
- Para tomar a decisão, o destinatário vê os títulos, datas e valores dos movimentos enviados, além das opções de orçamento pertinentes.
- O pedido e a resposta ficam no Cloudflare D1; o link expira após 30 dias e os dados expirados são limpos em chamadas seguintes à API. O link contém um token aleatório; qualquer pessoa com esse link consegue consultar os movimentos e a resposta.
- O token fica no fragmento do link e no corpo dos pedidos à API, nunca na query string. O Worker guarda o token como hash. A API limita novas tarefas a 10 por endereço de rede por dia e limpa hashes dos dias anteriores em chamadas à API.
- O pedido original fica na área privada da app por até 30 dias, é excluído das cópias de segurança Android e é apagado após importação bem-sucedida.
- A app volta a validar o pedido, o estado atual dos movimentos, a disponibilidade dos orçamentos, os valores e nomes das partes e a igualdade exata dos totais. Cria as partes e liga cada liquidação às parcelas selecionadas na mesma transação local.

## Ligação ao banco (Enable Banking)

- **Ativa desde a 1.6.0** (15 de novembro de 2026). A decisão anterior, de 8 de novembro, de abandonar a Enable Banking foi revertida pelo utilizador; a integração com Firebase não existe.
- Na app: `BankSync.kt` (chamadas ao Worker e token do dispositivo) e `BankDialog` em `MainActivity.kt` (Contas → ícone do banco num cartão de conta). A preparação e a importação da sincronização estão no `FinanceModel` (`prepareBankSync`), também em `MainActivity.kt`.
- Dois modos (desde a 1.19.0), escolhidos em `bankService()` (`BankSync.kt`): **servidor** (Worker, versão principal por omissão) e **direto** (`DirectBank.kt` + `EnableBanking.kt`): a app fala com a Enable Banking através da aplicação Enable Banking da própria pessoa, com a chave RSA no Android Keystore e o certificado carregado por ela na Enable Banking. O banco volta para `docs/ligacao-banco/`, que devolve o código à app (`<applicationId>://banco`); o prefixo do `state` (`p-`/`i-`) escolhe a versão. A versão independente usa sempre o modo direto; a principal passa a usá-lo depois de guardar o ID de uma aplicação (janela do banco → **Usar a minha própria aplicação Enable Banking**). As ligações das contas são guardadas por modo (`bank_link_…` e `bank_direct_link_…`).
- Modo direto: os pedidos não levam o IP do telemóvel (a app não o sabe sem um serviço externo), por isso contam como acessos sem o titular presente; alguns bancos limitam-nos a 4 por dia.
- No Worker: `cloudflare/classification-api/src/bank.js`. Rotas `/api/bank/banks`, `/api/bank/start`, `/banco/callback`, `/api/bank/finish`, `/api/bank/accounts`, `/api/bank/transactions` e `/api/bank/disconnect`. O consentimento dura 180 dias.
- Fluxo (1.18.2): `start` (app) → site do banco → `/banco/callback` mostra **Voltar à Carteira** com `pt.jokasman.carteira://banco?state=…&code=…` → a app (`ExternalLinks.kt`, `MainActivity` em `singleTask` com `onNewIntent`) chama `finish` com o seu `deviceToken`. O Worker só troca o código se o `deviceToken` for o do `start`; cada pedido serve uma vez. Isto impede que alguém comece uma ligação no telemóvel dele e envie o link do banco a outra pessoa para ler as contas dela. As versões da app anteriores à 1.18.2 já não conseguem concluir ligações novas.
- Proteções (dezembro de 2026):
  - removidas as rotas públicas `/banco/configurar`, `/api/bank/key` e `/api/bank/status`. Sem autenticação nem limite, aceitavam substituir a chave privada por qualquer chave que a Enable Banking aceitasse (por exemplo, uma antiga), faziam chamadas à Enable Banking a pedido de qualquer pessoa e mostravam o estado da aplicação;
  - limite diário por endereço de rede em cada rota (`BANK_RATE_LIMITS`: banks 30, start 10, accounts 200, transactions 200, disconnect 50), com hash diário do endereço na tabela `creation_rate_limits`;
  - as autorizações por concluir (`bank_pending`) expiram ao fim de 1 hora e são apagadas no início de cada nova autorização;
  - um dispositivo só consegue usar as contas que ele próprio autorizou;
  - a ligação só se conclui no telemóvel que a começou (dezembro de 2026, ver acima);
  - sessões com o consentimento expirado há mais de um dia são apagadas automaticamente (`cleanupBank`).
- Chave privada: só o secret `ENABLE_BANKING_PRIVATE_KEY`, gerado pelo workflow manual **Enable Banking keys**, que também publica o certificado público como artefacto durante 7 dias. Para rodar a chave, corre o workflow e carrega o certificado novo na Enable Banking. Se a D1 ainda tiver a cópia cifrada antiga (`bank_config`), o Worker usa-a enquanto decifrar com o secret atual; depois de uma rotação, passa a usar o secret.
- As tabelas `bank_config`, `bank_pending` e `bank_sessions` são criadas em execução (`ensureSchema`) porque o token do deploy não tem permissão para migrações D1.
- O Worker guarda por dispositivo (hash do token) a sessão, o banco, a lista de contas e a validade do consentimento. Os movimentos não ficam guardados no Worker.

## Fundos

- Separador **Fundos** com grupos (como o DebtMate). Desde a 1.12.0 só existem **envios** entre fundos do mesmo grupo: quem recebe fica a dever a quem enviou. Não há valor real, entradas nem saídas; saldo = a receber − a pagar, pode ser negativo. Pedido explícito do utilizador.
- Migração 14→15: dívidas (`EMPRESTIMO`) e pagamentos (`LIQUIDACAO`) passaram a `ENVIO` na mesma direção; entradas e saídas antigas ficaram marcadas como eliminadas; no histórico, as dívidas trocaram os nomes para quem enviou → quem recebeu.
- Lógica em `Funds.kt`, base de dados em `FinanceDb.kt` (tabelas `fund_groups`, `funds`, `fund_operations`, `fund_audit`), ecrãs em `FundsUi.kt`, ações em `FundsModel.kt`, importação do DebtMate em `FundsImport.kt` (o DebtMate exporta grupo, entidades, dívidas, pagamentos e histórico).
- Espelho no DebtMate (1.13.0): o código de ligação é lido em `ExternalLinks.kt`; desde a 1.18.2 a app mostra o servidor e pede confirmação antes de ligar, e recusa endereços com utilizador ou parâmetros. `MirrorSync.kt` envia um snapshot (`format: carteira-mirror`, versão 1) para `POST /api/mirror/snapshot` do backend DebtMate com a chave gerada em DebtMate → Carteira → Partilha. O DebtMate guarda-o em coleções próprias (`carteira_mirrors`, `carteira_snapshots`) e mostra-o só em consulta aos emails convidados (`/carteira`). Os orçamentos são calculados com as transações da conta em vigor, como no ecrã Orçamentos.

## Testes e CI

- App: `gradle testPrincipalDebugUnitTest testIndependenteDebugUnitTest` (JUnit 4 e `org.json` real na JVM). Cobre os Fundos, a importação do DebtMate, a importação CSV, os ficheiros da classificação, os cálculos de saldos e orçamentos (`Budgets.kt`), os links externos, a ligação direta à Enable Banking (`EnableBanking.kt`) a validação e os nomes das cópias de segurança (`BackupFormat.kt`) e o resumo semanal (`WeeklySummary.kt`: conteúdo, movimentos novos, próxima segunda-feira às 8h, também com mudança de hora). O código com Android (Keystore, rede, ecrãs) não tem testes automáticos: verificar num telemóvel.
- Worker: `npm test` em `cloudflare/classification-api` (Node 22, `node --test`, D1 simulada com `node:sqlite`, Enable Banking simulada).
- Workflow **Testes** (`.github/workflows/tests.yml`) em cada push, em qualquer branch. **Build Android APK** corre os testes das duas versões antes de compilar; **Deploy classification Worker** corre `npm test` antes de publicar.
- Os testes encontraram e corrigiram um erro: um pedido ou resposta de classificação com `requestId` vazio era aceite pela app. O Worker já o recusava.

## Android e entrega de APK

- `applicationId`: `pt.jokasman.carteira` (principal) e `pt.jokasman.carteira.independente` (versão independente, *product flavor* `independente`). Não os alteres para futuras atualizações.
- Cada build gera os dois APKs (`Carteira.apk` e `Carteira-independente.apk`), assinados com a mesma chave, e publica os dois na mesma release.
- O workflow **Build Android APK** compila em cada push para `main` que altere a app, assina com a chave dos secrets e publica a release `vX.Y.Z` com ligação direta: https://github.com/jokasman/carteira/releases/latest/download/Carteira.apk (e `…/Carteira-independente.apk`). Enviar sempre estas ligações ao utilizador. Numa execução manual noutro branch, publica a pré-release `teste` (https://github.com/jokasman/carteira/releases/download/teste/Carteira.apk).
- O certificado SHA-256 da assinatura é `43af88f1f82380dbc2d22205dbe44a8e8013dec2f2750ac1bfb995422708f83e` desde as primeiras versões; o workflow verifica a assinatura antes de publicar.
- Regra do utilizador: guardar todos os APKs novos em **Ambiente de Trabalho/Carteira APKs**. Não adicionar APKs ao Git.

## Decisões e verificação

- Os movimentos chegam pela ligação ao banco (Enable Banking) ou por CSV. Uma despesa pode ser guardada sem orçamento, editada e dividida sem associação obrigatória. Orçamentos continuam opcionais e podem ser associados depois.
- A app permanece nativa Android, com dados locais e sem sincronização das contas da app. O remetente carrega o pedido e descarrega a resposta JSON; o classificador trabalha no link sem ficheiros.
- O Worker é publicado automaticamente pelo workflow `.github/workflows/deploy-worker.yml` (push para `main` que altere `cloudflare/classification-api/` ou `docs/`, ou execução manual em Actions), com os secrets de repositório `CLOUDFLARE_API_TOKEN` e `CLOUDFLARE_ACCOUNT_ID`. O workflow usa `wranglerVersion: "4"`; versões antigas do Wrangler não leem `wrangler.jsonc`.
- O Worker e a D1 estão publicados na conta Cloudflare reclamada; o GitHub Pages serve a interface e chama a API do Worker. As migrações D1 (`migrations/`) não são aplicadas pelo workflow e continuam manuais (`wrangler d1 migrations apply --remote`); as tabelas do banco são criadas pelo próprio Worker.
- O Wrangler local não está autenticado na conta Cloudflare; não é necessário para publicar, porque o deploy corre no GitHub Actions.
- O GitHub Pages publica `docs/` a partir de `main`; `docs/classificacao/config.js` define a origem Worker da API.
- A página e o Worker validam as escolhas e cada liquidação por igualdade exata em cêntimos; a página e a Carteira validam novamente as partes das despesas divididas antes de importar. O Worker aceita uma única resposta por tarefa.
- No checkout de trabalho podem existir `.gradle/`, `app/build/` e `build/` não rastreados; não os adicionar ao Git.

## Prompt para continuar noutra conversa

Continua o desenvolvimento da app Android Carteira neste repositório: https://github.com/jokasman/carteira. Lê primeiro `CLAUDE.md` (mapa dos ficheiros, regras e testes) e depois, se precisares, `README.md` e `docs/estado-atual.md`; confirma a branch, o estado local e o `origin/main` antes de alterar. Mantém os `applicationId` `pt.jokasman.carteira` e `pt.jokasman.carteira.independente` e a assinatura atual. Os movimentos chegam pela ligação ao banco via Enable Banking (modo servidor: Worker `cloudflare/classification-api/src/bank.js`, chave privada só como secret do Worker; modo direto e versão independente: aplicação Enable Banking da própria pessoa, chave no Android Keystore, `DirectBank.kt`) ou por CSV. A classificação partilhada usa GitHub Pages + API Cloudflare Worker/D1, com retenção de 30 dias: o remetente carrega o pedido JSON na página e envia o link; o classificador não troca ficheiros; o remetente abre o mesmo link e descarrega o JSON de resposta para importar. Só podem ser partilhados os movimentos explicitamente selecionados. Antes de publicar, corre os testes (`gradle testPrincipalDebugUnitTest testIndependenteDebugUnitTest` e `npm test` em `cloudflare/classification-api`) e acrescenta testes quando mudares lógica financeira. Se houver um APK novo, guarda-o em Ambiente de Trabalho/Carteira APKs e não adiciones APKs nem pastas de build ao Git.
