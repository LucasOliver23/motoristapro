package com.motoristapro.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.motoristapro.ui.componentes.Icones
import com.motoristapro.ui.corridas.CorridasRoute
import com.motoristapro.ui.dashboard.DashboardRoute
import com.motoristapro.ui.financas.FinancasRoute
import com.motoristapro.ui.mais.MaisRoute
import com.motoristapro.ui.relatorios.RelatoriosRoute
import com.motoristapro.ui.theme.Lima
import com.motoristapro.ui.theme.TextoSecundario
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import com.motoristapro.ui.theme.Superficie

/**
 * As cinco abas, com o ícone que aparece na barra de baixo.
 *
 * Ícone de traço fino desenhado no próprio app ([Icones]) e não emoji: o emoji
 * tem cor própria e não acende em azul quando a aba abre. Casa, lista,
 * carteira, gráfico e pessoa são o que está no desenho do visual novo.
 */
enum class Aba(val rotulo: String, val icone: ImageVector, val iconeAberta: ImageVector) {
    INICIO("Início", Icones.Inicio, Icones.InicioPreenchido),
    CORRIDAS("Corridas", Icones.Corridas, Icones.CorridasPreenchido),
    FINANCAS("Finanças", Icones.Financas, Icones.FinancasPreenchido),
    // "Atividade" em vez de "Relatórios": a aba responde "como foi meu período",
    // e relatório é palavra de escritório, não de quem está dirigindo.
    RELATORIOS("Atividade", Icones.Atividade, Icones.AtividadePreenchido),
    MAIS("Menu", Icones.Menu, Icones.MenuPreenchido)
}

/** Estrutura principal: barra de abas embaixo e o conteúdo da aba selecionada. */
@Composable
fun AppRaiz() {
    var abaIndice by rememberSaveable { mutableIntStateOf(0) }
    val aba = Aba.entries[abaIndice]

    // O menu da bolha pede uma aba ao abrir o app. Zerado depois de atender,
    // senão o pedido voltaria a valer na próxima recomposição.
    LaunchedEffect(Unit) {
        NavegacaoRapida.abaPedida.collect { pedido ->
            if (pedido != null && pedido in Aba.entries.indices) {
                abaIndice = pedido
                NavegacaoRapida.abaPedida.value = null
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            // A barra usa o MESMO fundo da tela e sem a pílula de seleção do
            // A aba aberta vem com o ícone PREENCHIDO e em destaque; as outras em
            // contorno cinza. Sem cápsula colorida atrás: cor só para decidir (5.0).
            NavigationBar(containerColor = Superficie, tonalElevation = 0.dp) {
                Aba.entries.forEach { item ->
                    NavigationBarItem(
                        selected = item == aba,
                        onClick = { abaIndice = item.ordinal },
                        icon = { Icon(if (item == aba) item.iconeAberta else item.icone, contentDescription = null) },
                        label = { Text(item.rotulo) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = Lima,
                            selectedTextColor = Lima,
                            indicatorColor = Lima.copy(alpha = 0.14f),
                            unselectedIconColor = TextoSecundario,
                            unselectedTextColor = TextoSecundario
                        )
                    )
                }
            }
        }
    ) { padding ->
        // consumeWindowInsets: avisa os filhos que o espaco da barra de abas ja
        // foi descontado. Sem isso, uma tela cheia com imePadding() somava a
        // altura da barra ao recuo do teclado e deixava um buraco embaixo.
        Box(Modifier.fillMaxSize().consumeWindowInsets(padding).padding(padding)) {
            // Transição 5.2: deslize curto (180 ms) no lugar da troca seca —
            // a tela nova empurra a antiga e o "fantasma" de texto dobrado
            // que aparecia no vídeo some. Direção segue a ordem das abas.
            AnimatedContent(
                targetState = aba,
                transitionSpec = {
                    val dir = if (targetState.ordinal > initialState.ordinal) 1 else -1
                    (slideInHorizontally(tween(180)) { w -> dir * w / 3 } + fadeIn(tween(180))) togetherWith
                        (slideOutHorizontally(tween(180)) { w -> -dir * w / 3 } + fadeOut(tween(120)))
                },
                label = "abas"
            ) { abaAtual ->
                when (abaAtual) {
                    Aba.INICIO -> DashboardRoute(irPara = { abaIndice = it.ordinal })
                    Aba.CORRIDAS -> CorridasRoute()
                    Aba.FINANCAS -> FinancasRoute(irPara = { abaIndice = it.ordinal })
                    Aba.RELATORIOS -> RelatoriosRoute(irPara = { abaIndice = it.ordinal })
                    Aba.MAIS -> MaisRoute()
                }
            }
        }
    }
}
