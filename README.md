<!--
# SPDX-FileCopyrightText: Copyright 2026 PixelEmu contributors
# SPDX-License-Identifier: GPL-3.0-or-later
-->

# PixelEmu

Emulador de Nintendo Switch para **Android**, ajustado para o **Google Pixel 10 Pro**
(Tensor G5, GPU Imagination **PowerVR DXT-48-1536**).

O PixelEmu é um fork do [Eden](https://github.com/eden-emulator/mirror) (sucessor do yuzu),
importado do commit `1cd2ecd` (24/11/2026). Por cima dele há correções para os bugs do driver
Vulkan da PowerVR que fazem jogos crasharem ou aparecerem corrompidos no Pixel 10. A arquitetura
da GPU foi estudada pelas especificações do [freepvr](https://github.com/freesilicon/freepvr).

> O objetivo é rodar **Mario Kart 8 Deluxe**. Nenhum jogo, chave ou firmware vem junto: use
> dumps do seu próprio console.

## Instalação

1. Abra a aba **[Releases](../../releases)** deste repositório no celular e baixe o
   `PixelEmu-Pixel10Pro-<n>.apk` mais recente (cada build também fica em
   **Actions → Android APK → Artifacts**).
2. Instale o APK (permita "instalar apps desconhecidos" para o navegador/arquivos).
   O app se chama **PixelEmu** (`dev.pixelemu.pixel10pro`) e pode ficar instalado junto com o Eden.
3. Na primeira abertura, siga o assistente:
   - **Chaves:** selecione o seu `prod.keys` (e `title.keys`, se tiver).
   - **Firmware:** instale o firmware dumpado do seu Switch (arquivo `.zip` ou pasta).
   - **Pasta de jogos:** escolha a pasta com seus `.nsp`/`.xci`.
4. Para o Mario Kart 8 Deluxe, instale também a atualização e a DLC (se tiver os dumps) pela
   opção de instalar conteúdo no menu do app.

### Ajustes sugeridos para o Pixel 10 Pro

- **API gráfica:** Vulkan (padrão).
- **Escala de resolução:** 1x (Docked 720p/1080p nativo do jogo) para começar; suba depois se
  sobrar desempenho.
- **Extended Dynamic State:** pode deixar o padrão. Nesta GPU o PixelEmu desliga o EDS3 sozinho.
- **Shaders assíncronos:** ajudam com engasgos na primeira corrida de cada pista, mas podem
  deixar objetos invisíveis por alguns quadros. Teste com e sem.
- **Cache de pipeline Vulkan:** pode manter ligado. O PixelEmu descarta caches de outro
  driver/aparelho antes de entregá-los ao driver.

## O que muda em relação ao Eden

Todas as mudanças só valem para o driver `VK_DRIVER_ID_IMAGINATION_PROPRIETARY`, exceto as
marcadas como *geral*, que valem para qualquer GPU:

| Problema no Pixel 10 (PowerVR) | Correção |
|---|---|
| `vkCreateGraphicsPipelines` retorna `VK_ERROR_UNKNOWN` em shaders de pixel com `OpGroupNonUniformQuadSwap`/`QuadBroadcast` | Recurso de subgroup *quad* desativado. O recompilador usa a emulação por shuffle que já existe |
| Reduções de subgroup (`subgroupAdd`…) falham ao criar o pipeline | Recurso *arithmetic* desativado. O prefix-scan das queries usa o shader sem subgroups |
| SIGSEGV em `IMG_vkCmdClearAttachments` ([eden#561](https://github.com/eden-emulator/Issue-Reports/issues/561)) | Clears do rasterizador feitos por draw. A tela final limpa via `loadOp = CLEAR` (*geral*) |
| Framebuffer usado com render pass compatível, mas com load/store ops diferentes ([DriverBugs.md](docs/DriverBugs.md)) | Um framebuffer por variante de render pass |
| Render pass reiniciado no 2º draw depois de um clear adiado (store + reload completo do tile) | Continua no mesmo pass, que é compatível (*geral*) |
| Fault no setup de ZLS quando as ops de depth e stencil divergem | Ops de stencil espelham as de depth |
| Problemas com `VK_EXT_extended_dynamic_state3` | EDS3 nunca é ativado |
| Crash em `vkCreatePipelineCache` com cache antigo/de outro driver | Cabeçalho do cache (vendor/device/UUID) validado antes do uso (*geral*) |
| Saída corrompida/borrada na tela ([eden#398](https://github.com/eden-emulator/Issue-Reports/issues/398)) | Lista de formatos da swapchain sem misturar BGRA/RGBA, e shader de apresentação sem cadeia de branches (do fork `nicman23/mirror`, *geral*) |
| CPU Tensor G5 (Cortex-X4 + A725 + A520) | Opção de CMake `PIXELEMU_TENSOR_G5` (`-march=armv8.7-a -mtune=cortex-x4`, sem SVE). Fica desligada por enquanto, até a emulação estar estável no aparelho |
| Tela inicial fecha no Android 17 (consulta ao driver criava uma superfície Vulkan "fantasma") | Consulta sem janela e sem crash em caso de erro |
| Crash ao voltar do seletor de arquivos na configuração inicial | A página é redesenhada quando a tela do app foi recriada |
| Diagnóstico sem PC | Relatório de crash na abertura seguinte, com Copiar/Compartilhar |

### O que o freepvr informa

O freepvr documenta a ISA da GPU Volcanic (DXT-48-1536). Para um emulador de Switch, o dado
mais importante é este: **subgroups têm 128 lanes**, enquanto os warps do Maxwell do Switch têm
32. O hardware não tem instruções de troca entre lanes. O driver monta shuffle, ballot e
reduções em software, com o `sr14` (`inst_num` 0..127) e 16 registradores `SLOT`. Um shuffle
com índice divergente vira um loop de até 128 iterações. É nesses caminhos, montados em
software pelo driver, que aparecem os `VK_ERROR_UNKNOWN`. Por isso o PixelEmu os evita e cai nos
fallbacks do recompilador.

O freepvr não é um driver: são especificações e ferramentas offline. Não dá para "carregar" o
freepvr no lugar do driver da Google, como se faz com o Turnip nos Adreno.

## Compilando

O APK é gerado pelo GitHub Actions ([`.github/workflows/android.yml`](.github/workflows/android.yml))
a cada push: NDK r30 (`30.0.16248370`), CMake 3.31.6, `glslangValidator` e ccache.

Localmente (Linux, com Android SDK/NDK instalados):

```sh
.ci/android/build.sh -t standard -b Release
# APK em artifacts/
```

## Licença

GPL-3.0-or-later, igual ao Eden e ao yuzu. Veja [LICENSE.txt](LICENSE.txt) e [LICENSES/](LICENSES/).
O README original do Eden está em [docs/EDEN-README.md](docs/EDEN-README.md).
