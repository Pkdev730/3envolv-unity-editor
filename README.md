# 3ENVOLV UNITY EDITOR — v0.5.0

Projeto Android nativo (Kotlin) para inspeção local de bundles UnityFS.

## Implementado
- Seletor Android para abrir arquivos locais.
- Leitura experimental do cabeçalho UnityFS e diretório de blocos/entradas.
- Descompressão sem compressão e LZ4/LZ4HC (LZMA ainda não incluído).
- Extração individual de entradas de bundles UnityFS.
- Identificação por assinatura de PNG, JPEG, WebP, BMP, GIF, DDS, KTX e alguns contêineres.
- Pré-visualização de imagens suportadas pelo decodificador Android.
- Leitor defensivo inicial do cabeçalho SerializedFile (metadados básicos, versão, tamanho, data offset, endian e campos de versão quando disponíveis).

## Ainda não implementado
- Tabela de objetos SerializedFile e TypeTree completos.
- Decodificação/re-encodificação de Texture2D (incluindo formatos GPU como ASTC/ETC/Crunch).
- Interpretação/edição de Material e Shader.
- Substituição de objetos e reconstrução de AssetBundle.
- LZMA.

## Limites e segurança
- Limite de 512 MB por bundle e 64 MB por entrada exportada.
- Parser experimental: os formatos Unity variam por versão/plataforma. Teste cópias dos arquivos e mantenha os originais intactos.
- Todo processamento ocorre localmente no aparelho.

## Compilar
Abra a pasta no Android Studio com Android SDK 35. O Gradle precisa baixar `org.lz4:lz4-java:1.8.0`.

Application ID: `com.threeenvolv.unityeditor` • minSdk 23 • versionName 0.5.0.
Este pacote é código-fonte, não APK compilado.
