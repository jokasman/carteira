# API temporária de classificação

O GitHub Pages serve a página em `docs/` e esta chama a API do Worker Cloudflare. O D1 guarda o pedido e, quando enviado, a resposta. A página não coloca os movimentos no link: este contém um token aleatório de 256 bits, guardado como hash na base de dados.

## Publicação atual

O Worker e a D1 estão publicados na conta Cloudflare reclamada. A API está em `https://carteira-classificacao.faint-foxtail.workers.dev/api/`; a página de classificação está em `https://jokasman.github.io/carteira/classificacao/`. O Worker permite pedidos CORS da origem GitHub Pages. O Wrangler local não está autenticado nessa conta; futuras alterações ao Worker devem usar `wrangler login` ou um API Token limitado à conta.

Os links expiram após 30 dias. Depois de cada chamada à API, o Worker apaga pedidos expirados e hashes de limite antigos, sem depender de tarefas Cron. A criação está limitada a 10 pedidos por endereço de rede por dia; a base de dados guarda apenas um hash diário desse endereço para aplicar o limite.

## Configuração numa conta Cloudflare permanente

Na pasta `cloudflare/classification-api`:

1. Cria um API Token limitado à conta, com `Workers Scripts: Edit/Write`, `D1: Edit/Write` e `Account Settings: Read`.
2. Copia `.env.example` para `.env` e preenche o ID da conta e o token. O `.env` está ignorado pelo Git; não envies o token por mensagem nem o comites.
3. Cria a base de dados com `npx wrangler d1 create carteira-classificacao`.
4. Copia o `database_id` devolvido para `wrangler.jsonc`, substituindo o valor de exemplo.
5. Aplica a migração remota com `npx wrangler d1 migrations apply carteira-classificacao --remote`.
6. Publica com `npx wrangler deploy` e anota o endereço `*.workers.dev` devolvido.
7. Coloca o endereço do Worker, terminado em `/classificacao/`, em `window.CARTEIRA_CLASSIFICATION_APP_URL` no ficheiro `docs/classificacao/config.js`; a página usa esse endereço para chamar a API.
8. Publica o Worker e envia as alterações de página para `main`; o GitHub Pages publica a interface e o Worker mantém a API e a base de dados.

Não publiques um `database_id` de exemplo. O endereço da aplicação não é secreto; os tokens dos pedidos nunca devem ser registados nos logs.

## API

- `POST /api/create` recebe e valida o pedido JSON; responde com um token aleatório.
- `POST /api/load` recebe o token no corpo e devolve o pedido e, se existir, a resposta.
- `POST /api/submit` recebe o token e a resposta. O Worker valida a soma exata da divisão e aceita liquidações por `expensePartRefs` (`transactionId` + índice da parte); partes com orçamento não podem ser liquidadas. O remetente importa cada parte como movimento independente na Carteira. Só é aceite uma resposta por pedido.

As chamadas não guardam o token na query string. A página coloca-o apenas no fragmento do link, que não é enviado numa navegação HTTP normal.

## Ligação ao banco (Enable Banking)

O mesmo Worker serve a ligação ao banco da app (`src/bank.js`). A app chama estas rotas sem `Origin`; a autenticação é o `deviceToken` (43 carateres base64url, gerado e guardado cifrado no telemóvel), que o Worker só guarda como hash SHA-256.

| Rota | Limite por endereço de rede e por dia |
|---|---|
| `GET /api/bank/banks?country=PT` | 30 |
| `POST /api/bank/start` (inicia a autorização e devolve o link do banco) | 10 |
| `GET /banco/callback` (regresso do banco; só aceita um `state` criado há menos de 1 hora e não troca o código: mostra o link `pt.jokasman.carteira://banco?state=…&code=…` para a app) | — |
| `POST /api/bank/finish` (a app troca o código; só aceita o `deviceToken` que começou o pedido, e cada pedido só serve uma vez) | 20 |
| `POST /api/bank/accounts` | 200 |
| `POST /api/bank/transactions` | 200 |
| `POST /api/bank/disconnect` (revoga o consentimento e apaga a sessão) | 50 |

- Os limites estão em `BANK_RATE_LIMITS` e usam a tabela `creation_rate_limits` com um hash diário do endereço, como a classificação. Acima do limite, a resposta é `429`.
- Quem começa uma ligação não a consegue concluir com a autorização de outra pessoa: o código do banco vai para o telemóvel onde se autorizou, e o `finish` exige o mesmo `deviceToken` do `start`.
- Pedidos por concluir com mais de 1 hora e sessões com o consentimento expirado há mais de um dia são apagados em cada chamada (`cleanupBank`).
- Um dispositivo só vê, sincroniza e desliga as contas que ele próprio autorizou: pedir movimentos de outra conta dá `403`, e desligar uma conta de outro dispositivo não faz nada.
- As tabelas `bank_config`, `bank_pending` e `bank_sessions` são criadas pelo próprio Worker na primeira chamada (o token do deploy não tem permissão para migrações D1).
- A chave privada da aplicação Enable Banking (`ENABLE_BANKING_APP_ID` em `wrangler.jsonc`) é o secret `ENABLE_BANKING_PRIVATE_KEY`. Para a criar ou rodar, corre o workflow **Enable Banking keys** e carrega o certificado público (artefacto `Enable-Banking-certificado`) na Enable Banking. As antigas rotas `/banco/configurar`, `/api/bank/key` e `/api/bank/status` foram removidas (eram públicas e sem limite). Uma cópia cifrada antiga em `bank_config` continua a ser usada enquanto decifrar com o secret atual; depois de uma rotação, o Worker passa a usar o secret.

## Testes

```bash
cd cloudflare/classification-api
npm test   # node --test, Node 22 ou mais recente; sem dependências
```

Os testes (`test/`) correm o Worker com uma D1 simulada sobre `node:sqlite`, que aplica as migrações de `migrations/`, e com a Enable Banking substituída por um `fetch` falso. As assinaturas JWT são verificadas com `node:crypto`. Correm no workflow **Testes** e antes de cada deploy.

## Publicação automática

O workflow `.github/workflows/deploy-worker.yml` publica o Worker em cada push para `main` que altere esta pasta ou `docs/`, e pode ser executado manualmente em **Actions → Deploy classification Worker → Run workflow**. Antes do deploy corre `npm test`; se algum teste falhar, não publica.

- Requer os secrets de repositório `CLOUDFLARE_API_TOKEN` (modelo **Edit Cloudflare Workers**, limitado à conta do Worker) e `CLOUDFLARE_ACCOUNT_ID`. Nunca os guardar no repositório.
- Usa `wranglerVersion: "4"`. Com o Wrangler 3.x, o deploy falha com `Missing entry-point`, porque essa versão não lê `wrangler.jsonc`.
- Não aplica migrações D1; se uma migração nova for necessária, corre `npx wrangler d1 migrations apply carteira-classificacao --remote` com o Wrangler autenticado.
