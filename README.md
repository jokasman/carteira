# Carteira (Android)

Aplicação nativa Android de finanças pessoais, construída com Kotlin, Jetpack Compose e Room. Os dados são guardados localmente no dispositivo.

## Funcionalidades

- Painel com saldo, receitas, despesas, contas e movimentos recentes.
- Registo de despesas, receitas e transferências, com conta, nota e recorrência.
- Gestão de várias contas e carteiras.
- Orçamentos mensais e histórico de limites; despesas podem ficar sem orçamento e ser associadas depois.
- Tipos de orçamento: **Pagar** (pagas tu quando quiseres, ex.: renda), **Débito** (débito direto; fechas à mão quando quiseres) e **Variável** (aberto até ao fim do mês). Cada cartão tem a cor do tipo (azul, roxo, laranja) e há filtro por tipo no menu de ordenação dos Orçamentos.
- Fecho mensal de orçamentos: no detalhe de um orçamento, **Fechar este mês** retira-o da listagem por defeito e impede associá-lo a novas despesas nesse mês (pedidos de classificação, associação manual, importação CSV e divisão). Os registos existentes mantêm-se e o orçamento pode ser reaberto.
- Relatórios, filtros e ordenação de movimentos.
- Relatório PDF para comparar dois meses (Orçamentos → ⋮ → Comparar meses): mês anterior à esquerda e mês comparado à direita, agrupados pela comparação dos limites (abaixo do gasto anterior, alterado, igual). Opção «Início do mês» (limite novo e se cobre o gasto anterior) ou «Completo» (gasto / limite dos dois meses).
- Movimentos **tratados**: uma receita ou despesa sem orçamento pode ser marcada como tratada (interruptor «Movimento tratado» ao editar o movimento). Continua ativa e a contar no saldo, mas sai de «Por classificar» sem precisar de orçamento nem de liquidação — por exemplo, o reforço da conta no início do mês e a retirada da sobra no fim.
- Ligação ao banco (Enable Banking, só leitura): cada conta pode ser ligada a uma conta bancária e sincronizada, com pré-visualização dos movimentos e dos orçamentos sugeridos antes de importar. Ver [Ligação ao banco](#ligação-ao-banco).
- Importação de extratos CSV, deteção de duplicados e regras para associar orçamentos.
- Envio de movimentos selecionados para classificação e liquidação por outra pessoa.
- Interface em português e valores em euros.
- Fundos: dinheiro posto de parte para um fim (ex.: manutenção do carro), com saldo próprio, separado dos movimentos do banco.
- Cópia de segurança (**Contas** → ⋮): guarda todos os dados num ficheiro e restaura-os, para reinstalar a app ou mudar de telemóvel. Ver [Cópia de segurança](#cópia-de-segurança).
- Cópia e resumo semanais (**Contas** → ⋮ → **Cópia e resumo semanais**): à segunda-feira, cópia automática numa pasta e notificação que abre o e-mail com o resumo da semana. Ver [Cópia e resumo semanais](#cópia-e-resumo-semanais).
- Duas versões: a **principal** e a **independente**, para outras pessoas, que se liga ao banco com a aplicação Enable Banking da própria pessoa. Ver [Versão independente](#versão-independente).

## Fundos

No separador **Fundos** os fundos estão organizados em grupos, como no DebtMate. Os fundos são contas virtuais: não têm valor real nem entradas ou saídas, só **envios** entre eles.

- **Envio**: um fundo envia um valor a outro do mesmo grupo e quem recebe fica a dever esse valor a quem enviou. Na página de um fundo, **Enviar** e **Receber** registam o mesmo tipo de operação visto de cada lado.
- Para saldar uma dívida, o devedor envia de volta (botão **Saldar**, com valor ajustável para liquidação parcial). Envios nos dois sentidos compensam-se.
- **Saldo** de cada fundo = a receber − a pagar; pode ser negativo.
- Cada grupo tem os separadores **Saldos** (modo bruto e simplificado), **Envios** e **Histórico** (criações, edições e eliminações, com filtros e ordenação).

Um fundo só pode ser arquivado com saldo 0,00 € e só pode ser eliminado se não tiver envios. Os registos usam identificadores UUID, data de alteração e marcação de eliminado, para mais tarde poderem ser espelhados no DebtMate.

### Espelho no DebtMate (só consulta)

No DebtMate, em **Carteira → Partilha**, gera um código de ligação e escolhe os emails convidados. Na Carteira, em **Fundos → Espelho no DebtMate**, cola o código. A partir daí a app envia automaticamente, alguns segundos depois de cada alteração, uma cópia dos grupos, fundos, envios e histórico de alterações e o resumo dos orçamentos por mês (limite, gasto, fechado; sem movimentos). Os convidados entram no DebtMate com a conta Google desse email e veem tudo em modo de consulta. A chave fica cifrada com o Android Keystore; gerar um código novo ou revogar no DebtMate desliga a app anterior. Os grupos, dívidas e pagamentos antigos do DebtMate não são alterados.

### Importar do DebtMate

No DebtMate, abre o grupo, menu ⋮ → **Exportar para a Carteira** e guarda o ficheiro JSON. Na Carteira, em **Fundos → DebtMate**, escolhe esse ficheiro. Cada entidade passa a ser um fundo; cada dívida "X deve a Y" passa a envio de Y para X e cada pagamento "X pagou a Y" a envio de X para Y, pelo que os saldos ficam iguais aos do DebtMate. O histórico do DebtMate também é importado. Importar novamente o mesmo ficheiro não duplica registos.

## Ligação ao banco

Em **Contas**, o ícone do banco num cartão de conta abre a ligação ao banco dessa conta:

1. **Autorizar banco**: escolhe o banco (lista de bancos portugueses da Enable Banking). Abre-se a página do banco, onde autorizas o acesso só de leitura durante 180 dias. No fim, o banco volta à página `/banco/callback` do Worker, que mostra o botão **Voltar à Carteira**.
2. **Voltar à Carteira** abre a app, que termina a ligação. Depois escolhe a conta bancária que corresponde à conta da Carteira.
3. **Sincronizar agora** traz os movimentos e mostra uma pré-visualização. Na primeira vez, desde o dia do último movimento dessa conta (por exemplo, o último do CSV), ou dos últimos 90 dias se a conta estiver vazia. Depois, desde a última sincronização menos 5 dias. A pré-visualização mostra o orçamento sugerido para cada despesa (regras e palavras-chave); as que já têm orçamento aparecem com uma borda verde grossa. Só é importado o que deixares marcado. Os duplicados são ignorados, mesmo que o banco mude a data de lançamento, que se volte a ligar o banco (a ligação nova tem outro identificador) ou que o movimento já tenha sido dividido (as partes ficam com a mesma chave de importação e conta a soma delas). Ver `BankImportMatch.kt`.
4. Os movimentos ainda pendentes aparecem como **Banco · pendente** e são confirmados no mesmo registo quando o banco os lança.
5. **Desligar do banco** revoga o consentimento na Enable Banking e apaga a sessão no Worker.

A importação por CSV continua disponível para quem não quiser ligar o banco.

### Ligação direta (aplicação Enable Banking própria)

Em vez do Worker, a app pode falar diretamente com a Enable Banking através de uma aplicação Enable Banking da própria pessoa (gratuita, em modo restrito: só lê as contas ligadas no Control Panel dela). É o único modo da versão independente; na principal, ativa-se na janela do banco com **Usar a minha própria aplicação Enable Banking**.

- A chave RSA é criada no Android Keystore (`DirectBank.kt`) e nunca sai do telemóvel. A app mostra o certificado (`carteira-enable-banking.pem`), que se carrega ao registar a aplicação na Enable Banking, e guarda o ID da aplicação.
- A app assina os JWT e faz os pedidos à Enable Banking (`EnableBanking.kt`, com as mesmas regras do Worker). Os movimentos não passam por nenhum servidor da Carteira.
- O banco volta para a página estática `docs/ligacao-banco/` (`https://jokasman.github.io/carteira/ligacao-banco/`, a registar nos *Allowed redirect URLs*), que só mostra o botão **Voltar à Carteira**. O prefixo do `state` (`p-` ou `i-`) diz para que versão da app voltar. A app só aceita o `state` do pedido que ela própria começou há menos de 1 hora, e uma única vez.
- As sessões ficam nas preferências da app (fora das cópias de segurança). Cada modo tem as suas ligações de contas: mudar de modo não apaga as do outro.
- **A minha aplicação Enable Banking → Esquecer esta aplicação** revoga as sessões e apaga o ID; na principal, a app volta ao Worker.
- Sem o endereço IP do telemóvel, os pedidos contam como acessos sem o titular presente: alguns bancos limitam-nos a 4 por dia.

### Segurança da ligação ao banco

- A app identifica-se com um token aleatório do dispositivo, cifrado com o Android Keystore e excluído das cópias de segurança. O Worker guarda apenas o hash desse token.
- O Worker guarda, por dispositivo, a sessão da Enable Banking, o nome do banco, a lista de contas autorizadas e a validade do consentimento. Os movimentos passam pelo Worker, mas não ficam guardados.
- A chave privada da aplicação Enable Banking existe só como secret do Worker (`ENABLE_BANKING_PRIVATE_KEY`), gerado pelo workflow **Enable Banking keys**. Nenhuma rota pública permite lê-la ou substituí-la.
- Cada rota do banco tem um limite diário de pedidos por endereço de rede, contado com um hash diário (o IP não é guardado). Os limites estão em `BANK_RATE_LIMITS`, em `cloudflare/classification-api/src/bank.js`. As autorizações por concluir expiram ao fim de 1 hora.
- Uma conta só pode ser consultada ou desligada pelo dispositivo que a autorizou.
- A ligação só fica concluída no telemóvel que a começou. O Worker não troca o código de autorização quando o banco volta: entrega-o à app desse telemóvel (link `pt.jokasman.carteira://banco`), que o envia com o seu identificador. Assim, um link de autorização enviado por outra pessoa não lhe dá acesso ao teu banco.
- As sessões com o consentimento expirado são apagadas automaticamente.
- Espelho no DebtMate: antes de ligar, a app mostra o servidor para onde vão os dados e pede confirmação; recusa endereços enganadores (com utilizador ou parâmetros).

## Versão independente

Para instalar a Carteira no telemóvel de outra pessoa sem que os dados bancários dela passem pelo Worker deste repositório: `Carteira-independente.apk` (https://github.com/jokasman/carteira/releases/latest/download/Carteira-independente.apk). Guia passo a passo: [docs/versao-independente.md](docs/versao-independente.md).

- É o mesmo código com outro `applicationId` (`pt.jokasman.carteira.independente`, *product flavor* `independente` com `BuildConfig.INDEPENDENTE = true`). Pode estar instalada ao lado da principal e uma nunca atualiza a outra.
- O banco usa sempre a ligação direta; o código do servidor do banco nunca é chamado.
- É assinada com a mesma chave da principal. Não se atualiza sozinha: só quando a pessoa instala uma versão nova.
- As ações opcionais que enviam dados para fora (pedido de classificação, espelho no DebtMate) funcionam como na principal e só são usadas se a pessoa as escolher.

## Cópia de segurança

Em **Contas** → ⋮: **Guardar cópia de todos os dados** grava o ficheiro da base de dados (`carteira-copia-AAAA-MM-DD.db`) onde a pessoa escolher; **Restaurar uma cópia** substitui todos os dados pelos da cópia e reinicia a app (`Backup.kt`).

- Antes de restaurar, a cópia é verificada (cabeçalho SQLite, versão da base de dados, tabelas da Carteira) e a app mostra quantas contas e movimentos tem. Cópias de versões antigas são migradas ao abrir; de versões mais recentes são recusadas (`BackupFormat.kt`).
- Os dados atuais só são apagados depois de a cópia estar no lugar; se algo falhar, voltam.
- O ficheiro não é cifrado e tem todos os dados: guardar num sítio seguro.
- A ligação ao banco não vai na cópia (fica nas preferências e no Keystore): num telemóvel novo, liga-se o banco outra vez.

### Cópia e resumo semanais

Em **Contas** → ⋮ → **Cópia e resumo semanais** (`WeeklyBackup.kt`, `WeeklyBackupUi.kt`). Todas as segundas-feiras, por volta das 8:00 (WorkManager; o Android pode atrasar um pouco se o telemóvel estiver em poupança de energia):

1. se houver pasta escolhida, a app guarda lá uma cópia de todos os dados (`carteira-semanal-AAAA-MM-DD.db`, o mesmo formato da cópia manual) e apaga as mais antigas, ficando as últimas 8. Os outros ficheiros da pasta nunca são tocados;
2. mostra uma notificação. Ao tocar nela, abre-se a aplicação de e-mail (por exemplo, o Gmail) com o resumo já escrito e o destinatário preenchido; basta carregar em **Enviar**.

O resumo (`WeeklySummary.kt`, testado) é texto simples, com:

- cada orçamento do mês (ou dos dois meses, na mudança de mês): valor previsto, usado e quanto falta ou foi excedido;
- o saldo de cada fundo, por grupo;
- os movimentos dos orçamentos e os envios entre fundos (criados, alterados ou eliminados) desde o último resumo. Também aparecem movimentos com data antiga que só entraram depois (importados do banco mais tarde ou postos num orçamento depois).

Não há servidor: o e-mail sai da conta de e-mail do telemóvel e funciona igual na versão independente. O resumo conta como enviado quando o e-mail é aberto (a app não sabe se se carregou em Enviar). O primeiro resumo mostra os últimos 7 dias. Também há **Enviar resumo agora** e **Guardar cópia agora**. As definições ficam em `carteira_prefs` (fora das cópias); no Android 13 ou mais recente é preciso autorizar as notificações.

## Classificar movimentos com outra pessoa

Em **Movimentos**, mantém premido um movimento e seleciona os restantes que queres enviar. Toca no ícone de partilha e guarda o pedido JSON no dispositivo; a app abre a página de classificação. O pedido inclui apenas os movimentos selecionados que sejam elegíveis. Para cada despesa, só seguem os orçamentos disponíveis no mês respetivo. Para rever uma liquidação existente, seleciona a receita e todas as despesas já associadas.

Na página [Classificar e liquidar](https://jokasman.github.io/carteira/classificacao/), o remetente carrega o pedido JSON da Carteira e recebe uma ligação curta. A outra pessoa abre essa ligação, atribui orçamentos e/ou liquida receitas sem carregar nem descarregar ficheiros. Também pode dividir uma despesa em duas partes, dar nome e valor a cada uma e atribuir-lhes orçamentos opcionais. A soma tem de igualar exatamente o valor original. Cada parte sem orçamento aparece individualmente na liquidação; as partes com orçamento não aparecem. A divisão pode ser guardada sem orçamento nem liquidação. Ao importar, cada parte passa a ser um movimento normal da Carteira e pode voltar a ser dividida ou liquidada. Quando termina, o classificador avisa o remetente. Este abre o mesmo link, descarrega o JSON e, na Carteira, revê as decisões e toca em **Aplicar decisões**.

### Privacidade

O pedido contém somente os movimentos selecionados e os campos necessários à decisão. Não inclui a base de dados, contas ou notas. O pedido e a resposta ficam no Cloudflare D1; o link expira após 30 dias e os dados expirados são limpos em chamadas seguintes à API. O link contém apenas um token aleatório de acesso; qualquer pessoa com esse link consegue consultar o pedido e a resposta. O serviço usa um hash diário do endereço de rede para limitar a criação a 10 pedidos por dia e limpa hashes de dias anteriores em chamadas à API. A app guarda também o pedido na área privada por até 30 dias, exclui-o das cópias de segurança Android e valida novamente cada escolha antes de importar.

### Publicação

O GitHub Pages publica a pasta `docs` da branch `main`. A página usa a API do Worker Cloudflare para o armazenamento temporário; a configuração e as instruções estão em `cloudflare/classification-api/`.

As ligações de classificação antigas, criadas antes do armazenamento temporário, continuam a abrir a página de compatibilidade `docs/classificacao/legacy.html`.

## Abrir e executar

Abra esta pasta no Android Studio, aguarde a sincronização do Gradle e execute a configuração `app` num dispositivo/emulador Android 8.0 ou posterior. O projeto usa Android Gradle Plugin 8.7.3, Kotlin 2.0.21, Compose e Room.

## Testes

- **App** (JUnit, corre na JVM sem telemóvel): `gradle testPrincipalDebugUnitTest testIndependenteDebugUnitTest`. Os testes estão em `app/src/test/java/pt/carteira/app/`:
  - `FundsTest`: saldos, compensação entre pares, modo simplificado, validação e histórico dos envios;
  - `DebtMateImportTest`: leitura do ficheiro do DebtMate, saldos iguais aos do DebtMate e reimportação sem duplicados;
  - `BankCsvImportTest`: colunas, codificações, datas, valores e linhas repetidas dos extratos CSV;
  - `BankImportMatchTest`: repetidos na sincronização com o banco (nova ligação, movimentos divididos, pendentes confirmados);
  - `ClassificationJsonTest`: pedidos e respostas da classificação partilhada;
  - `BudgetsTest`: saldo das contas, somas ao cêntimo, gasto e limite dos orçamentos por mês.
  - `ExternalLinksTest`: regresso do banco à app (esquema de cada versão) e código de ligação do espelho (servidor mostrado, endereços enganadores recusados);
  - `EnableBankingTest`: ligação direta (JWT verificado com uma chave RSA, pedidos, sessões, conversão dos movimentos como no Worker, páginas e erros);
  - `BackupFormatTest`: validação das cópias de segurança.
  
  Os cálculos de saldos e orçamentos estão em `Budgets.kt`, fora da interface, para poderem ser testados.
- **Worker** (Node 22, sem dependências): `npm test` em `cloudflare/classification-api/`. Simula a D1 com `node:sqlite` (aplicando as migrações) e a Enable Banking com um `fetch` falso. Cobre a classificação partilhada (validação, tokens, expiração, limite diário) e a ligação ao banco (fluxo completo, isolamento entre dispositivos, limites, chave privada).
- O workflow **Testes** corre os dois conjuntos em cada push, em qualquer branch. Os workflows que publicam o APK e o Worker também correm os testes e não publicam se algum falhar.

## APK e instalação

O `applicationId` da versão principal é `pt.jokasman.carteira` (o da independente é `pt.jokasman.carteira.independente`). Mantém estes identificadores para que o Android reconheça novas versões como atualizações da mesma app. A instalação antiga com `pt.carteira.app` continua separada e os dados locais não migram automaticamente.

O workflow **Build Android APK** compila quando um push para `main` altera a app ou a configuração Gradle, assina com a chave guardada em GitHub Secrets e publica o artefacto `Carteira-APK` (as duas versões) quando o build tem sucesso. Se os secrets não estiverem disponíveis, o workflow não publica o APK. Cada build também publica o APK numa release do GitHub com ligação direta ao ficheiro `.apk`: no `main`, a release `vX.Y.Z` (a mais recente está sempre em https://github.com/jokasman/carteira/releases/latest/download/Carteira.apk e https://github.com/jokasman/carteira/releases/latest/download/Carteira-independente.apk); numa execução manual noutro branch, a pré-release `teste` (https://github.com/jokasman/carteira/releases/download/teste/Carteira.apk e `…/teste/Carteira-independente.apk`). O repositório é público, por isso estes APKs ficam públicos. Nunca guardar a chave ou a palavra-passe no repositório. Os APKs não devem ser adicionados ao Git.

## Estado e decisões

Para o estado atual, os resultados de build e as instruções de continuidade, consulta [docs/estado-atual.md](docs/estado-atual.md). Para agentes de IA (mapa dos ficheiros, regras e testes): [CLAUDE.md](CLAUDE.md), também disponível como `AGENTS.md`. Os movimentos chegam por duas vias: a ligação ao banco via Enable Banking (ativa desde a versão 1.6.0) e a importação de extratos CSV. A antiga ideia de usar Firebase foi abandonada.

Os movimentos e as contas continuam no dispositivo. A classificação envia apenas os movimentos selecionados para armazenamento temporário na Cloudflare e não dá acesso à base de dados local nem às contas bancárias. A ligação ao banco é só de leitura e cada pessoa autoriza-a no site do próprio banco.
