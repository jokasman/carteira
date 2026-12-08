# Carteira — versão independente: guia de instalação

Guia para instalar a Carteira no telemóvel de outra pessoa, com a sincronização dos movimentos do banco.
Fazem-se os passos juntos, uma vez, em cerca de 15 minutos. Depois, a pessoa só usa a app.

## Como funciona

- A versão independente liga-se ao banco com uma **aplicação Enable Banking da própria pessoa** (gratuita).
- A chave que autentica essa aplicação é criada **no telemóvel** (Android Keystore) e nunca sai de lá.
- Os movimentos vão do banco para a Enable Banking e daí para o telemóvel. **Não passam pelo servidor da Carteira**
  nem por mais nenhum.
- No fim da autorização, o banco abre uma página estática
  (`https://jokasman.github.io/carteira/ligacao-banco/`), que só tem o botão **Voltar à Carteira**. O código que lá
  aparece não serve de nada sem a chave do telemóvel.
- A app **nunca se atualiza sozinha**. Só muda quando a pessoa instala uma versão nova.
- Ações opcionais que enviam dados para fora (só se a pessoa as usar): pedir classificação de movimentos (página web)
  e espelho no DebtMate.

## O que é preciso

- Telemóvel Android 8 ou mais recente.
- Um e-mail para criar a conta na Enable Banking.
- Os dados de acesso ao banco (homebanking ou app do banco).
- De preferência, um computador para o painel da Enable Banking (também dá no navegador do telemóvel).

## 1. Instalar a app

1. No telemóvel, abrir:
   https://github.com/jokasman/carteira/releases/latest/download/Carteira-independente.apk
2. Abrir o ficheiro descarregado. Se o Android pedir, permitir **Instalar apps desconhecidas** para o navegador ou
   para a app de ficheiros.
3. Se o Play Protect avisar que a app é desconhecida, tocar em **Instalar mesmo assim**.
4. Abrir a Carteira e criar a conta do banco em **Contas** (por exemplo, «Conta à ordem»).

## 2. Guardar o certificado da app

1. Em **Contas**, tocar no ícone do banco do cartão da conta. Abre o ecrã **Configurar**.
2. Tocar em **Guardar** (fica, por exemplo, em Transferências) ou em **Enviar** (por e-mail, para o abrir no
   computador). O ficheiro chama-se `carteira-enable-banking.pem`.

Não fechar a app: a seguir vai ser preciso colar o ID da aplicação neste ecrã.

## 3. Criar a aplicação na Enable Banking

Os nomes dos menus podem variar ligeiramente.

1. Em https://enablebanking.com, criar conta (Sign up) com o e-mail da pessoa e entrar no **Control Panel**.
2. Em **Applications**, registar uma aplicação nova (**Register new application**):
   - ambiente: **Production**;
   - nome: `Carteira`;
   - **Allowed redirect URLs**: `https://jokasman.github.io/carteira/ligacao-banco/` (exatamente assim, com a `/` no
     fim; o botão **Copiar** da app copia-o);
   - se pedir: política de privacidade `https://jokasman.github.io/carteira/privacidade.html` e termos
     `https://jokasman.github.io/carteira/termos.html`; e-mail de contacto: o da pessoa;
   - chave: escolher **carregar um certificado** (upload public certificate) e escolher `carteira-enable-banking.pem`.
     **Não** escolher gerar a chave no navegador: a chave tem de ser a do telemóvel.
3. Ativar a aplicação com **Activate by linking accounts**: escolher o banco e entrar com os dados do banco. As contas
   autorizadas aqui são as únicas que a app vai conseguir ler (modo gratuito «restrito»). A aplicação deve ficar
   **Active** e **Restricted**.
4. Copiar o **Application ID** (tem a forma `aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee`).

## 4. Ligar a app ao banco

1. Na Carteira, colar o Application ID e tocar em **Guardar e continuar**.
2. Tocar em **Autorizar banco**, escolher o banco e autorizar no site do banco (é uma segunda autorização, desta vez
   para a app).
3. No fim, tocar em **Voltar à Carteira** e escolher a conta do banco que corresponde à conta da app.
4. Tocar em **Sincronizar agora**, rever os movimentos e importar.

Para outra conta da app: ícone do banco dessa conta → **Já autorizei: escolher conta**.

## Depois de instalada

- **Sincronizar**: ícone do banco da conta → **Sincronizar agora**.
- **A cada 180 dias** o banco pede nova autorização: ícone do banco → **Autorizar banco**.
- **Cópia de segurança**: **Contas** → menu ⋮ → **Guardar cópia de todos os dados**. Guardar o ficheiro num sítio
  seguro (por exemplo, o Google Drive): tem todos os dados. Para recuperar, **Restaurar uma cópia**. A ligação ao banco
  não vai na cópia: num telemóvel novo, repetir os passos 2 a 4 (o certificado é outro, por isso é preciso carregá-lo
  na aplicação Enable Banking ou registar uma nova).
- **Cópia e resumo semanais** (recomendado): **Contas** → menu ⋮ → **Cópia e resumo semanais**. Ativar, escrever o
  e-mail da pessoa e escolher uma pasta (de preferência sincronizada com o Google Drive). À segunda-feira de manhã
  aparece uma notificação: tocar nela e carregar em **Enviar** no e-mail. Permitir as notificações quando o Android
  perguntar.
- **Atualizar**: abrir o mesmo link do passo 1 e instalar por cima. Os dados e a ligação ao banco ficam.
- **Desligar o banco**: ícone do banco → **Desligar do banco** (revoga a autorização). Para esquecer a aplicação Enable
  Banking: ícone do banco → **A minha aplicação Enable Banking** → **Esquecer esta aplicação**.

## Problemas comuns

| Mensagem ou sintoma | O que fazer |
|---|---|
| «A Enable Banking recusou a chave desta app» | Confirmar o Application ID e se o certificado carregado é o desta app (passo 2). |
| A autorização termina mas não aparecem contas | No Control Panel, ligar essas contas com **Activate by linking accounts** e autorizar outra vez na app. |
| «O banco ou a Enable Banking limitaram os acessos por hoje» | O banco limita os acessos diários. Tentar no dia seguinte. |
| «Este pedido de ligação expirou» | O pedido dura 1 hora. Tocar outra vez em **Autorizar banco**. |
| O botão **Voltar à Carteira** não abre a app | Confirmar que a página foi aberta no mesmo telemóvel onde está a app e que é a versão independente. |
