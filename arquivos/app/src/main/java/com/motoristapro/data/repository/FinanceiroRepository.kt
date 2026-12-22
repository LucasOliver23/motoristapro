package com.motoristapro.data.repository

import com.motoristapro.data.local.AppDatabase
import com.motoristapro.data.local.dao.CasaDoMapa
import com.motoristapro.data.local.dao.FaixaHoraria
import com.motoristapro.data.local.dao.ResumoOfertas
import com.motoristapro.data.local.dao.ResumoPeriodo
import com.motoristapro.data.local.dao.TempoConectado
import com.motoristapro.data.local.dao.TotaisJornada
import com.motoristapro.data.local.dao.TrechoCorrida
import com.motoristapro.data.local.dao.TotalPorCategoria
import com.motoristapro.data.local.entity.PerfilCusto
import com.motoristapro.data.local.entity.CategoriaDespesa
import com.motoristapro.data.local.entity.Configuracao
import com.motoristapro.data.local.entity.Corrida
import com.motoristapro.data.local.entity.CustoFixo
import com.motoristapro.data.local.entity.Despesa
import com.motoristapro.data.local.entity.ItemManutencao
import com.motoristapro.data.local.entity.Jornada
import com.motoristapro.data.local.entity.OfertaRecebida
import com.motoristapro.data.local.entity.Plataforma
import com.motoristapro.data.local.model.CorridaComPlataforma
import com.motoristapro.data.local.model.ConsumoCombustivel
import com.motoristapro.data.local.model.CustoKmPorCategoria
import com.motoristapro.data.local.model.CustoPorKm
import com.motoristapro.data.local.model.GanhoPorHora
import com.motoristapro.data.local.model.LucroDiario
import com.motoristapro.data.local.model.ResumoPlataforma
import com.motoristapro.pacote.ConfigPacote
import com.motoristapro.service.ResumoCorrida
import com.motoristapro.pacote.PacoteTaxa
import com.motoristapro.pacote.PlanoPacote
import android.util.Log
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId

/** Converte datas do calendário em intervalos [inicio, fim) de epoch millis no fuso do aparelho. */
object Periodo {
    private val zona: ZoneId get() = ZoneId.systemDefault()

    fun dia(data: LocalDate = LocalDate.now()): Pair<Long, Long> =
        data.atStartOfDay(zona).toInstant().toEpochMilli() to
            data.plusDays(1).atStartOfDay(zona).toInstant().toEpochMilli()

    /** Semana de segunda a domingo que contém [data]. */
    fun semana(data: LocalDate = LocalDate.now()): Pair<Long, Long> {
        val segunda = data.minusDays((data.dayOfWeek.value - 1).toLong())
        return segunda.atStartOfDay(zona).toInstant().toEpochMilli() to
            segunda.plusDays(7).atStartOfDay(zona).toInstant().toEpochMilli()
    }

    /** Últimos [dias] dias, incluindo hoje. */
    fun ultimosDias(dias: Int, hoje: LocalDate = LocalDate.now()): Pair<Long, Long> =
        hoje.minusDays((dias - 1).toLong()).atStartOfDay(zona).toInstant().toEpochMilli() to
            hoje.plusDays(1).atStartOfDay(zona).toInstant().toEpochMilli()

    fun mes(mes: YearMonth = YearMonth.now()): Pair<Long, Long> =
        mes.atDay(1).atStartOfDay(zona).toInstant().toEpochMilli() to
            mes.plusMonths(1).atDay(1).atStartOfDay(zona).toInstant().toEpochMilli()

    /**
     * Emite a data de hoje e reemite à meia-noite.
     * Tudo que é "de hoje" deriva deste Flow, então vira o dia sozinho com o app aberto.
     */
    fun hoje(): Flow<LocalDate> = flow {
        while (true) {
            val hoje = LocalDate.now()
            emit(hoje)
            val ateMeiaNoite = Duration.between(LocalDateTime.now(), hoje.plusDays(1).atStartOfDay()).toMillis()
            delay(ateMeiaNoite.coerceAtLeast(1_000))
        }
    }.distinctUntilChanged()
}

/** Marca das corridas criadas pelo botão "Registrar" da janela da oferta. */
const val OBS_JANELA_OFERTA = "Registrada pela janela da oferta"

/** Pacote do app 99 Motorista. */
const val PACOTE_99 = "com.app99.driver"

/** Origem gravada nas corridas que o botão "Registrar" da janela da oferta cria. */
const val ORIGEM_LEITOR = "Leitor de ofertas"

/**
 * Ponte entre os DAOs e a UI/serviços.
 *
 * - Leituras retornam Flow: a tela se atualiza sozinha quando o banco muda.
 * - Escritas são suspend: o Room já executa em thread própria, não precisa de withContext.
 * - Nenhuma soma é feita em Kotlin: todos os totais vêm prontos do SQLite.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FinanceiroRepository(
    private val db: AppDatabase,
    /** O pacote 0% de taxa escolhido (vem das preferências). */
    private val pacote: () -> ConfigPacote = { ConfigPacote() },
    /** O veículo ativo (v14): o que for lançado agora vai para ele. */
    val veiculoAtivo: kotlinx.coroutines.flow.StateFlow<Long> =
        kotlinx.coroutines.flow.MutableStateFlow(com.motoristapro.data.local.entity.Veiculo.PRIMEIRO)
) {
    private val veiculoDao = db.veiculoDao()

    /** Lançamento novo vai para o veículo ativo; editar um antigo não muda o veículo dele. */
    private fun ativo(): Long = veiculoAtivo.value

    private val corridaDao = db.corridaDao()
    private val despesaDao = db.despesaDao()
    private val configuracaoDao = db.configuracaoDao()
    private val relatorioDao = db.relatorioDao()
    private val jornadaDao = db.jornadaDao()
    private val plataformaDao = db.plataformaDao()
    private val ofertaDao = db.ofertaDao()
    private val perfilCustoDao = db.perfilCustoDao()
    private val custoFixoDao = db.custoFixoDao()
    private val manutencaoDao = db.manutencaoDao()

    // ================================================================== corridas

    suspend fun registrarCorrida(corrida: Corrida): Long {
        require(corrida.valorCentavos >= 0) { "Valor da corrida não pode ser negativo" }
        require(corrida.distanciaMetros >= 0 && corrida.deslocamentoMetros >= 0) { "Distância inválida" }
        // Antes de gravar: o pacote de ganhos olha as corridas de ANTES desta.
        // Falhar aqui não pode impedir a corrida de ser salva.
        runCatching { lancarPacoteSePrecisar(corrida) }
            .onFailure { Log.w("MotoristaPro", "Falha ao lançar o pacote da 99", it) }
        return corridaDao.inserir(if (corrida.id == 0L) corrida.copy(veiculoId = ativo()) else corrida)
    }

    /**
     * Corrida da 99 com o pacote 0% ligado e "lançar sozinho": se o pacote
     * atual acabou (dia virou, 3 dias passaram, limite de ganhos usado),
     * lança a compra do próximo como despesa "Taxa do app".
     */
    private suspend fun lancarPacoteSePrecisar(corrida: Corrida) {
        val cfg = pacote()
        if (!cfg.ativo || !cfg.lancarSozinho) return
        val p99 = plataformaDao.buscarPorNome(nomePlataforma(PACOTE_99)) ?: return
        if (corrida.plataformaId != p99.id) return

        val ultima = despesaDao.ultimaComPrefixo(CategoriaDespesa.TAXA_APP, PlanoPacote.PREFIXO_DESCRICAO)
        val ganhos = if (ultima != null && cfg.plano.porGanhos)
            corridaDao.ganhosDaPlataforma(p99.id, ultima.dataEm, Long.MAX_VALUE) else 0
        val zona = ZoneId.systemDefault()
        val precisa = PacoteTaxa.precisaLancar(
            plano = cfg.plano,
            diaDaCorrida = Instant.ofEpochMilli(corrida.inicioEm).atZone(zona).toLocalDate(),
            diaDaUltimaCompra = ultima?.let { Instant.ofEpochMilli(it.dataEm).atZone(zona).toLocalDate() },
            ganhosDesdeACompraCentavos = ganhos
        )
        if (!precisa) return
        despesaDao.inserir(
            Despesa(
                veiculoId = corrida.veiculoId.takeIf { corrida.id != 0L } ?: ativo(),
                categoria = CategoriaDespesa.TAXA_APP,
                valorCentavos = cfg.plano.precoCentavos,
                dataEm = corrida.inicioEm,
                descricao = cfg.plano.descricao
            )
        )
    }

    /**
     * A corrida que o resumo da 99 descreve já está no app? Procura de 45 min
     * antes a 30 min depois do horário do resumo, com até R$ 1,00 de diferença.
     */
    suspend fun corridaDoResumo99(r: ResumoCorrida, momento: Long): Corrida? {
        val p99 = plataformaDao.buscarPorNome(nomePlataforma(PACOTE_99)) ?: return null
        val marca = marcaDoResumo(r)
        val achada = corridaDao.buscarParecida(
            plataformaId = p99.id,
            valorCentavos = r.valorCentavos,
            tolerancia = 100,
            desde = momento - 45 * 60_000,
            ate = momento + 30 * 60_000,
            referencia = momento,
            marca = marca
        ) ?: return null
        // Fica marcada com este resumo: o próximo resumo de mesmo valor não a reaproveita.
        if (achada.observacao != marca) corridaDao.atualizar(achada.copy(observacao = marca))
        return achada
    }

    /** "Resumo 99 · 930|6700|750|2026-10-17T08:15:24": uma corrida, um resumo. */
    private fun marcaDoResumo(r: ResumoCorrida) = "Resumo 99 · ${r.assinatura}"

    /** Registra a corrida a partir do resumo da 99, com o valor final e os endereços. */
    suspend fun registrarDoResumo99(r: ResumoCorrida, momento: Long): Long {
        val p99 = plataformaDao.buscarPorNome(nomePlataforma(PACOTE_99))
            ?: plataformaDao.listarTodas().firstOrNull()
            ?: error("Nenhuma plataforma cadastrada")
        return registrarCorrida(
            Corrida(
                plataformaId = p99.id,
                origem = r.origem ?: ORIGEM_LEITOR,
                destino = r.destino.orEmpty(),
                valorCentavos = r.valorCentavos,
                distanciaMetros = r.metros,
                duracaoSegundos = r.segundos,
                inicioEm = momento,
                observacao = marcaDoResumo(r)
            )
        )
    }

    /** O que o pacote da 99 custou de fato no período (as compras lançadas). */
    fun pacoteDoPeriodo(inicio: Long, fim: Long): Flow<Long> =
        despesaDao.observarTotalComPrefixo(CategoriaDespesa.TAXA_APP, PlanoPacote.PREFIXO_DESCRICAO, inicio, fim)

    /** Corridas da 99 no período (valor, sem gorjeta). */
    fun ganhos99DoPeriodo(inicio: Long, fim: Long): Flow<Long> =
        corridaDao.observarGanhosPorNome(nomePlataforma(PACOTE_99), inicio, fim)

    /** Última compra do pacote, para a barra do pacote de ganhos. */
    fun ultimoPacote(): Flow<Despesa?> =
        despesaDao.observarUltimaComPrefixo(CategoriaDespesa.TAXA_APP, PlanoPacote.PREFIXO_DESCRICAO)

    suspend fun atualizarCorrida(corrida: Corrida) = corridaDao.atualizar(corrida)

    suspend fun excluirCorrida(id: Long) = corridaDao.excluirPorId(id)

    fun corridasDoPeriodo(inicio: Long, fim: Long): Flow<List<CorridaComPlataforma>> =
        corridaDao.observarPorPeriodo(inicio, fim)

    fun corridasDeHoje(): Flow<List<CorridaComPlataforma>> =
        Periodo.hoje().flatMapLatest { dia ->
            val (ini, fim) = Periodo.dia(dia)
            corridaDao.observarPorPeriodo(ini, fim)
        }

    fun plataformasAtivas(): Flow<List<Plataforma>> = plataformaDao.observarAtivas()

    /**
     * Registra a corrida a partir da janela da oferta (botão "Registrar").
     * A plataforma vem do pacote do app lido (Uber / 99); km e tempo já são totais.
     */
    suspend fun registrarCorridaDaOferta(
        valorReais: Double,
        km: Double,
        minutos: Int,
        pacote: String?,
        enderecos: List<String> = emptyList()
    ): Long {
        val nome = nomePlataforma(pacote)
        val plataforma = plataformaDao.buscarPorNome(nome)
            ?: plataformaDao.listarTodas().firstOrNull()
            ?: error("Nenhuma plataforma cadastrada")
        return registrarCorrida(
            Corrida(
                plataformaId = plataforma.id,
                // Os endereços da oferta ficam na corrida: dá para abrir no mapa depois.
                origem = enderecos.firstOrNull() ?: ORIGEM_LEITOR,
                destino = enderecos.drop(1).lastOrNull().orEmpty(),
                valorCentavos = Math.round(valorReais * 100),
                distanciaMetros = Math.round(km * 1000),
                duracaoSegundos = minutos * 60L,
                inicioEm = System.currentTimeMillis(),
                observacao = OBS_JANELA_OFERTA
            )
        )
    }

    // ================================================================== despesas

    suspend fun registrarDespesa(despesa: Despesa): Long {
        require(despesa.valorCentavos > 0) { "Valor da despesa deve ser maior que zero" }
        return despesaDao.inserir(if (despesa.id == 0L) despesa.copy(veiculoId = ativo()) else despesa)
    }

    /** Atalho do botão "Abastecer". */
    suspend fun registrarAbastecimento(
        valorCentavos: Long,
        litrosMl: Long? = null,
        odometroKm: Long? = null,
        dataEm: Long = System.currentTimeMillis()
    ): Long = registrarDespesa(
        Despesa(
            categoria = CategoriaDespesa.COMBUSTIVEL,
            valorCentavos = valorCentavos,
            dataEm = dataEm,
            descricao = "Abastecimento",
            litrosMl = litrosMl,
            odometroKm = odometroKm
        )
    )

    suspend fun atualizarDespesa(despesa: Despesa) = despesaDao.atualizar(despesa)

    suspend fun excluirDespesa(id: Long) = despesaDao.excluirPorId(id)

    fun despesasDoPeriodo(inicio: Long, fim: Long): Flow<List<Despesa>> =
        despesaDao.observarPorPeriodo(inicio, fim)

    fun despesasPorCategoria(inicio: Long, fim: Long): Flow<List<TotalPorCategoria>> =
        despesaDao.observarTotalPorCategoria(inicio, fim)

    suspend fun ultimoOdometro(): Long? = despesaDao.ultimoAbastecimentoComOdometro()?.odometroKm

    /** O último abastecimento com km do painel (km e quando), para o hodômetro do app. */
    suspend fun ultimoAbastecimentoComOdometro(veiculoId: Long = ativo()): Despesa? =
        despesaDao.ultimoAbastecimentoComOdometroDo(veiculoId)

    /**
     * Metros que o GPS mediu em jornadas que COMEÇARAM a partir de [desde],
     * contando a aberta. É o que soma ao último km lido no painel.
     */
    suspend fun metrosGpsDesde(desde: Long, veiculoId: Long = ativo()): Long {
        val encerradas = jornadaDao.metrosEncerradosDesde(desde, veiculoId)
        val aberta = jornadaDao.ativa()?.takeIf { it.inicioEm >= desde && it.veiculoId == veiculoId }?.metrosGps ?: 0
        return encerradas + aberta
    }

    // ================================================================== totais de HOJE

    /** Faturamento de hoje (centavos). */
    fun faturamentoHoje(): Flow<Long> = porDia { ini, fim -> corridaDao.observarFaturamento(ini, fim) }

    /** Despesas de hoje (centavos). */
    fun despesasHoje(): Flow<Long> = porDia { ini, fim -> despesaDao.observarTotal(ini, fim) }

    /** Lucro líquido de hoje = faturamento − despesas (centavos). */
    fun lucroLiquidoHoje(): Flow<Long> = porDia { ini, fim -> corridaDao.observarLucroLiquido(ini, fim) }

    /** Faturamento, despesas, lucro, corridas, km e tempo de hoje numa única query. */
    fun resumoHoje(): Flow<ResumoPeriodo> = porDia { ini, fim -> corridaDao.observarResumo(ini, fim) }

    // ================================================================== totais por período

    fun resumoDoPeriodo(inicio: Long, fim: Long): Flow<ResumoPeriodo> =
        corridaDao.observarResumo(inicio, fim)

    /** Km e tempo das últimas corridas do veículo ativo (velocidade da régua). */
    fun ultimosTrechos(limite: Int = 30): Flow<List<TrechoCorrida>> =
        veiculoAtivo.flatMapLatest { corridaDao.observarUltimosTrechos(it, limite) }

    fun resumoDoMes(mes: YearMonth = YearMonth.now()): Flow<ResumoPeriodo> {
        val (ini, fim) = Periodo.mes(mes)
        return corridaDao.observarResumo(ini, fim)
    }

    /** Uma linha por dia (inclui lucro estimado pelo custo/km). */
    fun lucroDiario(inicio: Long, fim: Long): Flow<List<LucroDiario>> =
        relatorioDao.observarLucroDiario(inicio, fim)

    /** Custo real por km no mês: despesas ÷ km rodado. */
    fun custoPorKmDoMes(mes: YearMonth = YearMonth.now()): Flow<CustoPorKm> {
        val (ini, fim) = Periodo.mes(mes)
        return relatorioDao.observarCustoPorKm(ini, fim)
    }

    fun resumoDaSemana(data: LocalDate = LocalDate.now()): Flow<ResumoPeriodo> {
        val (ini, fim) = Periodo.semana(data)
        return corridaDao.observarResumo(ini, fim)
    }

    fun resumoPorPlataforma(inicio: Long, fim: Long): Flow<List<ResumoPlataforma>> =
        relatorioDao.observarResumoPorPlataforma(inicio, fim)

    fun ganhoPorHoraDoDia(inicio: Long, fim: Long): Flow<List<GanhoPorHora>> =
        relatorioDao.observarGanhoPorHoraDoDia(inicio, fim)

    fun custoKmPorCategoria(inicio: Long, fim: Long): Flow<List<CustoKmPorCategoria>> =
        relatorioDao.observarCustoKmPorCategoria(inicio, fim)

    fun custoPorKm(inicio: Long, fim: Long): Flow<CustoPorKm> =
        relatorioDao.observarCustoPorKm(inicio, fim)

    suspend fun consumoCombustivel(inicio: Long, fim: Long): ConsumoCombustivel =
        relatorioDao.consumoCombustivel(inicio, fim)

    // ================================================================== jornada (turno)

    fun jornadaAtiva(): Flow<Jornada?> = jornadaDao.observarAtiva()

    suspend fun obterJornadaAtiva(): Jornada? = jornadaDao.ativa()

    /** Abre um turno (ou devolve o que já está aberto). */
    suspend fun iniciarJornada(): Jornada {
        jornadaDao.ativa()?.let { return it }
        val nova = Jornada(inicioEm = System.currentTimeMillis(), veiculoId = ativo())
        return nova.copy(id = jornadaDao.inserir(nova))
    }

    suspend fun encerrarJornada(id: Long, fimEm: Long = System.currentTimeMillis()) =
        jornadaDao.encerrar(id, fimEm)

    suspend fun atualizarMetrosJornada(id: Long, metros: Long) = jornadaDao.atualizarMetros(id, metros)

    suspend fun pausarJornada(id: Long, em: Long = System.currentTimeMillis()) =
        jornadaDao.pausar(id, em)

    suspend fun retomarJornada(id: Long, agora: Long = System.currentTimeMillis()) =
        jornadaDao.retomar(id, agora)

    fun jornadasDoPeriodo(inicio: Long, fim: Long): Flow<List<Jornada>> =
        jornadaDao.observarPorPeriodo(inicio, fim)


    /** Tempo conectado no período, já contando a jornada aberta (ver JornadaDao). */
    fun tempoConectado(inicio: Long, fim: Long, agora: Long = System.currentTimeMillis()): Flow<TempoConectado> =
        jornadaDao.observarTempoConectado(inicio, fim, agora)

    fun totaisJornadasEncerradas(inicio: Long, fim: Long): Flow<TotaisJornada> =
        jornadaDao.observarTotaisEncerradas(inicio, fim)

    // ================================================================== histórico de ofertas

    suspend fun salvarOferta(oferta: OfertaRecebida): Long = ofertaDao.inserir(oferta)

    /** Últimas ofertas lidas pelo leitor (Início, 5.2). */
    fun ultimasOfertas(n: Int): Flow<List<OfertaRecebida>> = ofertaDao.observarUltimas(n)

    suspend fun marcarOfertaRegistrada(id: Long) = ofertaDao.marcarRegistrada(id)

    /**
     * Apaga a leitura e, se ela tinha virado corrida pelo botão "Registrar", a
     * corrida junto: senão o cartão some mas o valor continua no lucro do dia
     * (o caso da corrida aceita e depois cancelada). Devolve se levou a corrida.
     */
    suspend fun excluirOferta(id: Long): Boolean {
        val oferta = ofertaDao.buscarPorId(id)
        val corrida = oferta?.takeIf { it.registrada }?.let { corridaDaOferta(it) }
        corrida?.let { corridaDao.excluirPorId(it.id) }
        ofertaDao.excluirPorId(id)
        return corrida != null
    }

    /** A corrida criada a partir desta oferta, se o motorista tocou em "Registrar". */
    suspend fun corridaDaOferta(oferta: OfertaRecebida): Corrida? =
        if (!oferta.registrada) null
        else corridaDao.buscarDaOferta(
            observacao = OBS_JANELA_OFERTA,
            valorCentavos = oferta.valorCentavos,
            desde = oferta.recebidaEm - 60_000,
            ate = oferta.recebidaEm + 3 * 60 * 60_000,
            referencia = oferta.recebidaEm
        )

    /** Apaga as leituras com R$/km impossível no período. Devolve quantas saíram. */
    suspend fun limparOfertasSuspeitas(inicio: Long, fim: Long): Int =
        ofertaDao.apagarSuspeitas(inicio, fim, OfertaRecebida.TETO_REAIS_KM_CENTAVOS)

    fun ofertasDoPeriodo(inicio: Long, fim: Long): Flow<List<OfertaRecebida>> =
        ofertaDao.observarPorPeriodo(inicio, fim)

    fun resumoOfertas(inicio: Long, fim: Long): Flow<ResumoOfertas> = ofertaDao.observarResumo(inicio, fim)

    // ---------------------------------------------------------- perfil de custo

    /** Respostas do assistente de custo. null = o motorista ainda não preencheu. */
    fun perfilCusto(): Flow<PerfilCusto?> = perfilCustoDao.observar()

    suspend fun obterPerfilCusto(): PerfilCusto? = perfilCustoDao.obter()

    suspend fun salvarPerfilCusto(perfil: PerfilCusto) = perfilCustoDao.salvar(perfil)

    /** Faixas de 2 h do dia com o R$/km médio das ofertas — os "melhores horários". */
    /** Corridas e ofertas de cada app no período, já na comparação (Comparar apps). */
    fun comparacaoApps(inicio: Long, fim: Long): Flow<List<com.motoristapro.comparar.ResultadoApp>> =
        kotlinx.coroutines.flow.combine(
            corridaDao.observarPorApp(inicio, fim),
            ofertaDao.observarPorApp(inicio, fim),
            configuracao()
        ) { corridas, ofertas, cfg ->
            com.motoristapro.comparar.ComparacaoApps.montar(
                corridas.map { com.motoristapro.comparar.CorridasDoApp(it.plataforma, it.corridas, it.valorCentavos, it.metros, it.segundos) },
                ofertas.map { com.motoristapro.comparar.OfertasDoApp(it.plataforma, it.total, it.aceitas) },
                cfg.custoKmCentavos
            )
        }

    /** As corridas registradas somadas por dia × faixa de 2 h × app (Melhores horários). */
    fun fatiasHorariasDasCorridas(inicio: Long, fim: Long): Flow<List<com.motoristapro.horarios.FatiaCorridas>> =
        corridaDao.observarFatiasHorarias(inicio, fim).map { lista ->
            lista.map {
                com.motoristapro.horarios.FatiaCorridas(
                    it.diaSemana, it.faixa, it.plataforma, it.corridas, it.valorCentavos, it.metros, it.segundos
                )
            }
        }

    fun faixasHorarias(inicio: Long, fim: Long, minimoOfertas: Int = 3): Flow<List<FaixaHoraria>> =
        ofertaDao.observarFaixasHorarias(inicio, fim, minimoOfertas)

    /** Faixas de 2 h de um dia da semana só (-1 = todos). Tela "Melhores horários". */
    fun faixasHorariasDoDia(
        inicio: Long,
        fim: Long,
        diaSemana: Int,
        minimoOfertas: Int = 1
    ): Flow<List<FaixaHoraria>> =
        ofertaDao.observarFaixasPorDiaDaSemana(inicio, fim, diaSemana, minimoOfertas)

    /** O mapa de calor dia da semana x faixa de 2 h, para a aba Atividade. */
    fun mapaDeCalor(inicio: Long, fim: Long): Flow<List<CasaDoMapa>> =
        ofertaDao.observarMapaDeCalor(inicio, fim)

    /** Mantém só os últimos [dias] dias de ofertas. */
    suspend fun limparOfertasAntigas(dias: Int = 180): Int =
        ofertaDao.apagarAntesDe(System.currentTimeMillis() - dias * 24L * 60 * 60 * 1000)

    // ================================================================== manutencao

    /** Os itens do veículo ATIVO: cada veículo tem a sua manutenção. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun manutencoes(): Flow<List<ItemManutencao>> =
        veiculoAtivo.flatMapLatest { manutencaoDao.observarDoVeiculo(it) }

    suspend fun salvarManutencao(item: ItemManutencao) {
        require(item.nome.isNotBlank()) { "Informe o que é" }
        require(item.intervaloKm > 0) { "Informe de quantos em quantos km" }
        require(item.odometroUltimaKm >= 0) { "Hodômetro inválido" }
        if (item.id == 0L) manutencaoDao.inserir(item.copy(veiculoId = ativo())) else manutencaoDao.atualizar(item)
    }

    suspend fun excluirManutencao(id: Long) = manutencaoDao.excluirPorId(id)

    // ================================================================== veiculos (v14)

    fun veiculos(): Flow<List<com.motoristapro.data.local.entity.Veiculo>> = veiculoDao.observarTodos()

    suspend fun obterVeiculo(id: Long) = veiculoDao.buscar(id)

    suspend fun salvarVeiculo(v: com.motoristapro.data.local.entity.Veiculo): Long {
        require(v.nome.isNotBlank()) { "Dê um nome ao veículo" }
        return if (v.id == 0L) veiculoDao.inserir(v) else v.id.also { veiculoDao.atualizar(v) }
    }

    /** Só apaga veículo sem nada lançado: corrida e manutenção não podem ficar sem dono. */
    suspend fun excluirVeiculo(id: Long) {
        require(id != com.motoristapro.data.local.entity.Veiculo.PRIMEIRO) { "O primeiro veículo não pode ser apagado" }
        require(id != ativo()) { "Troque de veículo antes de apagar este" }
        require(veiculoDao.lancamentos(id) == 0) { "Este veículo já tem corridas ou despesas lançadas" }
        manutencaoDao.observarDoVeiculo(id).first().forEach { manutencaoDao.excluirPorId(it.id) }
        veiculoDao.excluir(id)
    }

    fun lucrosPorVeiculo(inicio: Long, fim: Long) = veiculoDao.observarLucros(inicio, fim)

    fun manutencoesDo(veiculoId: Long): Flow<List<ItemManutencao>> = manutencaoDao.observarDoVeiculo(veiculoId)

    suspend fun quantosVeiculos(): Int = veiculoDao.todos().size

    // ================================================================== custos fixos

    fun custosFixos(): Flow<List<CustoFixo>> = custoFixoDao.observarTodos()

    /** Soma mensal dos custos fixos ativos (centavos). */
    fun custoFixoMensal(): Flow<Long> = custoFixoDao.observarTotalMensal()

    suspend fun salvarCustoFixo(c: CustoFixo) {
        require(c.nome.isNotBlank()) { "Informe o nome" }
        require(c.valorMensalCentavos > 0) { "Valor deve ser maior que zero" }
        if (c.id == 0L) custoFixoDao.inserir(c) else custoFixoDao.atualizar(c)
    }

    suspend fun excluirCustoFixo(id: Long) = custoFixoDao.excluir(id)

    /**
     * Reescreve os custos fixos que vieram do assistente de custo.
     *
     * Apaga e recria em vez de atualizar: assim, um custo que o motorista zerou
     * no assistente (trocou o seguro por um mais barato, quitou o financiamento)
     * some da lista, em vez de ficar cobrando pelo resto da vida. O que ele
     * digitou à mão (origem MANUAL) não é tocado.
     */
    suspend fun substituirCustosFixosDoAssistente(itens: List<Pair<String, Long>>) {
        custoFixoDao.apagarPorOrigem(CustoFixo.ASSISTENTE)
        itens.filter { it.second > 0 }.forEach { (nome, valor) ->
            custoFixoDao.inserir(
                CustoFixo(nome = nome, valorMensalCentavos = valor, origem = CustoFixo.ASSISTENTE)
            )
        }
    }

    // ================================================================== configuração

    /** Nunca nulo: se a linha ainda não existir, devolve os valores padrão. */
    fun configuracao(): Flow<Configuracao> =
        configuracaoDao.observar().map { it ?: Configuracao() }

    suspend fun obterConfiguracao(): Configuracao = configuracaoDao.obter() ?: Configuracao()

    suspend fun salvarConfiguracao(config: Configuracao) {
        require(config.custoKmCentavos >= 0 && config.tarifaMinimaCentavos >= 0) { "Valores negativos" }
        configuracaoDao.salvar(config.copy(id = Configuracao.ID_UNICO))
    }

    suspend fun definirTarifaMinima(centavos: Long) =
        salvarConfiguracao(obterConfiguracao().copy(tarifaMinimaCentavos = centavos))

    suspend fun definirCustoKm(centavos: Long) =
        salvarConfiguracao(obterConfiguracao().copy(custoKmCentavos = centavos))

    // ================================================================== interno

    /** Recalcula o intervalo de "hoje" a cada virada de dia e troca a query ativa. */
    private fun <T> porDia(consulta: (inicio: Long, fim: Long) -> Flow<T>): Flow<T> =
        Periodo.hoje().flatMapLatest { dia ->
            val (ini, fim) = Periodo.dia(dia)
            consulta(ini, fim)
        }
}

/** Nome da plataforma a partir do pacote do app lido pelo leitor. */
fun nomePlataforma(pacote: String?): String = when (pacote) {
    "com.ubercab.driver" -> "Uber"
    "com.app99.driver" -> "99"
    "br.com.ifood.driver.app" -> "iFood"
    "sinet.startup.inDriver" -> "inDrive"
    else -> "Particular"
}

/** Custo fixo por dia trabalhado (centavos): total mensal ÷ dias trabalhados no mês. */
fun custoFixoDiario(mensalCentavos: Long, diasTrabalhoMes: Int): Long =
    if (mensalCentavos > 0 && diasTrabalhoMes > 0) mensalCentavos / diasTrabalhoMes else 0

/** Formata centavos -> "R$ 1.234,56" (independe do idioma do aparelho). */
fun Long.emReais(): String {
    val negativo = this < 0
    val abs = kotlin.math.abs(this)
    val inteiro = (abs / 100).toString().reversed().chunked(3).joinToString(".").reversed()
    val centavos = (abs % 100).toString().padStart(2, '0')
    return (if (negativo) "-R$ " else "R$ ") + inteiro + "," + centavos
}
