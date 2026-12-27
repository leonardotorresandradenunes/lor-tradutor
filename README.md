# LOR Tradutor

Tradutor flutuante Android em tempo real para **áudios, vídeos e textos** — pensado para uso prático com WhatsApp, Telegram, YouTube, Reels e arquivos de mídia locais, com reprodução automática no alto-falante, fone com fio ou Bluetooth.

## Recursos

- **Tradução ao vivo**: a bolha escuta o som do celular (`AudioPlaybackCapture`) ou o microfone, separa a fala em frases e mostra e fala a tradução. Avisa quando o app de origem bloqueia a captura.
- **Áudio**: escolha um arquivo ou use *Compartilhar → LOR Tradutor* no WhatsApp ou Telegram. O resultado sai em texto e voz.
- **Vídeo**: abre no próprio app com legenda e voz traduzidas, sincronizadas com o vídeo (até 20 minutos).
- **Texto e tela**: cole ou compartilhe um texto, ou traduza o que está na tela pela bolha.
- **Voz natural**: usa as vozes do Gemini e, se o limite acabar, a melhor voz do aparelho.

## Quem faz o quê

| Etapa | Serviço |
| --- | --- |
| Ouvir (fala para texto) | Gemini, com a chave da própria pessoa |
| Traduzir | Google Tradutor, sempre |
| Falar (texto para voz) | Gemini, ou a voz do aparelho |

Com a versão do Gemini em *Automática*, o app passa para o próximo modelo quando um é aposentado ou fica sem cota. Chaves Groq (`gsk_`) e OpenAI (`sk-`) também servem para ouvir.

O Google Tradutor é usado pelo endereço público `translate.googleapis.com`, sem chave. Ele não é uma API oficial e pode limitar o uso.

## Conectar a conta Google

1. Em **Configurações**, escolha sua conta e toque em **Criar ou copiar minha chave**.
2. Copie a chave no Google AI Studio e volte ao app. Ele testa e salva sozinho.

A chave e a conta ficam no aparelho e são mantidas nas atualizações. Para isso, todo APK precisa ser assinado com a **mesma chave de assinatura** do anterior.

## Como compilar

Requisitos: JDK 17 e Android SDK (API 34).

```bash
./gradlew assembleDebug
```

Testes: `./gradlew testDebugUnitTest`

O APK de debug será gerado em:
`app/build/outputs/apk/debug/app-debug.apk`
