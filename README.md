# LOR Tradutor

Tradutor flutuante Android em tempo real para **áudios, vídeos e textos** — pensado para uso prático com WhatsApp, Telegram, YouTube, Reels e arquivos de mídia locais, com reprodução automática no alto-falante, fone com fio ou Bluetooth.

## Recursos

- **Bolha Flutuante em Tempo Real (`AudioPlaybackCapture`)**: Captura o áudio interno (`USAGE_MEDIA`) de outros aplicativos sem precisar gravar pelo microfone, detecta fala (VAD) e traduz em tempo real.
- **Texto + Áudio simultâneos**: Exibe legenda flutuante discreta com o texto original e traduzido enquanto reproduz a voz traduzida via `TextToSpeech` (configurável para Texto+Voz, Só Voz ou Só Texto).
- **Tradução de Arquivos (Áudio e Vídeo)**: Selecione qualquer áudio ou vídeo do aparelho (ou use *Compartilhar -> LOR Tradutor* direto do WhatsApp/Telegram) para extrair o áudio nativamente (`MediaExtractor` + `MediaCodec`), transcrever, traduzir e ouvir.
- **Tradução de Texto**: Cole ou compartilhe textos para traduzir e ouvir imediatamente.
- **Configurável no App**: Escolha provedor STT (Groq Whisper, OpenAI Whisper ou endpoint compatível), cole sua chave de API direto nas Configurações, ajuste idioma de destino (padrão do aparelho) e velocidade da voz.
- **Visual nativo do aparelho**: Material 3 com *Dynamic Colors* (cores do sistema) e suporte automático ao idioma do aparelho (`pt-BR` / `en`).

## Configuração da Chave de API

1. Crie uma chave gratuita na [Groq Console](https://console.groq.com/) (modelo padrão `whisper-large-v3-turbo`) ou OpenAI.
2. Abra o **LOR Tradutor** -> **Configurações** e cole sua chave, **ou** preencha a constante `STT_API_KEY` em `FloatingTranslatorService.kt` antes de compilar.

## Como compilar

Requisitos: JDK 17 e Android SDK (API 34).

```bash
./gradlew assembleDebug
```

O APK de debug será gerado em:
`app/build/outputs/apk/debug/app-debug.apk`
