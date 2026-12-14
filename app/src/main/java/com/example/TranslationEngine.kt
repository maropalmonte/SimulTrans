package com.example.simultrans

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Envoltorio simple sobre el motor de LiteRT-LM para hacer traducciones
 * puntuales (sin memoria entre turnos) y consultas libres (con o sin
 * imágenes adjuntas) con el modelo Gemma 4 E2B.
 *
 * Cada llamada a [translate] o [ask] abre una conversación nueva, para que
 * el modelo no arrastre contexto de turnos anteriores.
 */
/** Resultado del modo intérprete: transcripción, traducción e idioma de origen detectado. */
data class InterpreteResultado(val original: String, val traduccion: String, val idiomaOrigen: String)

class TranslationEngine(private val modelFile: File) {
    private lateinit var engine: Engine
    private val mutex = Mutex()
    val isModelPresent: Boolean
        get() = modelFile.exists() && modelFile.length() > 0

    /**
     * Conversación "viva" de la pestaña Asistente IA. Se reutiliza entre
     * turnos para que el modelo recuerde lo hablado antes (p. ej. "¿y en
     * Francia?" después de una pregunta sobre capitales). Se cierra y
     * se pone a null al borrar la conversación, para empezar de cero.
     */
    private var assistantConversation: Conversation? = null

    private companion object {
        /** Estilo de respuesta del Asistente IA: breve por defecto, extenso solo si se conversa. */
        const val INSTRUCCION_ASISTENTE = """
Eres un asistente útil. Responde en el mismo idioma en que te escribe el usuario.
Sé conciso y directo por defecto: responde en pocas frases (normalmente 1 a 3), sin
introducciones, sin repetir la pregunta y sin listas largas, salvo que te pidan detalle.
Excepción: si el usuario quiere conversar o practicar un idioma para mejorar su
vocabulario, mantén una conversación natural y más extensa, con vocabulario útil, y
corrige con amabilidad sus errores si los hay.
No uses formato markdown (asteriscos, almohadillas, viñetas): tus respuestas se leen en voz alta."""
    }

    suspend fun initialize() = withContext(Dispatchers.IO) {
        val config = EngineConfig(
            modelPath = modelFile.absolutePath,
            // CPU es lo más compatible entre dispositivos. Si tu app solo
            // apunta a gama media/alta, puedes cambiar a Backend.GPU() para
            // más velocidad (requiere declarar libOpenCL.so en el manifest).
            backend = Backend.CPU(),
            // Necesario para que el modelo pueda procesar las imágenes que
            // se adjuntan desde la pestaña "Asistente IA" (fotos o páginas
            // de PDF rasterizadas). Gemma 4 E2B es multimodal de fábrica.
            visionBackend = Backend.CPU(),
            // Necesario para el reconocimiento de voz propio (transcribe):
            // en vez de depender del SpeechRecognizer del sistema (que en
            // algunos fabricantes, como Samsung, no respeta los paquetes
            // offline instalados), Gemma 4 E2B reconoce audio de forma
            // nativa sin salir de la app.
            audioBackend = Backend.CPU(),
        )
        engine = Engine(config)
        engine.initialize()
    }

    suspend fun translate(text: String, fromLangName: String, toLangName: String): String =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val systemInstruction = """
                    Eres un traductor profesional simultáneo.
                    Traduce SIEMPRE del $fromLangName al $toLangName.
                    Responde ÚNICAMENTE con la traducción, sin explicaciones,
                    sin comillas y sin repetir el texto original.
                    Traduce el SENTIDO, no palabra por palabra: usa la expresión natural que diría un nativo y evita traducciones literales de modismos y de verbos con varios significados (por ejemplo, «¿cómo te encuentras?» significa «¿cómo te sientes?»).
                """.trimIndent()
                val conversationConfig = ConversationConfig(
                    systemInstruction = Contents.of(systemInstruction),
                )
                engine.createConversation(conversationConfig).use { conversation ->
                    conversation.sendMessage(text).toString().trim()
                }
            }
        }

    /**
     * Consulta libre al modelo, con 0 o varias imágenes adjuntas (fotos
     * sueltas, o páginas de un PDF ya rasterizadas a imagen por quien
     * llama a esta función). No lleva instrucción de sistema fija: el
     * usuario escribe la pregunta tal cual.
     */
    suspend fun ask(prompt: String, images: List<File> = emptyList()): String =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val partes = mutableListOf<Content>()
                partes.add(Content.Text(prompt))
                images.forEach { img -> partes.add(Content.ImageFile(img.absolutePath)) }
                val contents = Contents.of(*partes.toTypedArray())
                engine.createConversation().use { conversation ->
                    conversation.sendMessage(contents).toString().trim()
                }
            }
        }

    /**
     * Igual que [ask], pero reutilizando siempre la misma [Conversation]
     * del Asistente IA en vez de abrir una nueva en cada turno: así el
     * modelo mantiene el contexto de lo hablado anteriormente mientras no
     * se llame a [resetAssistantConversation] (p. ej. al pulsar "Borrar
     * conversación").
     */
    suspend fun askWithContext(prompt: String, images: List<File> = emptyList()): String =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val conversation = assistantConversation
                    ?: engine.createConversation(
                        ConversationConfig(systemInstruction = Contents.of(INSTRUCCION_ASISTENTE))
                    ).also { assistantConversation = it }
                val partes = mutableListOf<Content>()
                partes.add(Content.Text(prompt))
                images.forEach { img -> partes.add(Content.ImageFile(img.absolutePath)) }
                val contents = Contents.of(*partes.toTypedArray())
                conversation.sendMessage(contents).toString().trim()
            }
        }

    /**
     * Consulta puntual del Asistente en una conversación nueva (con la misma
     * instrucción de estilo), que se descarta al terminar. Se usa cuando el mensaje
     * es muy largo (resultados de Internet) para no llenar la memoria de la
     * conversación viva, que tiene un límite de tokens.
     */
    suspend fun askOneShot(prompt: String, images: List<File> = emptyList()): String =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val partes = mutableListOf<Content>()
                partes.add(Content.Text(prompt))
                images.forEach { img -> partes.add(Content.ImageFile(img.absolutePath)) }
                val contents = Contents.of(*partes.toTypedArray())
                engine.createConversation(
                    ConversationConfig(systemInstruction = Contents.of(INSTRUCCION_ASISTENTE))
                ).use { it.sendMessage(contents).toString().trim() }
            }
        }

    /**
     * Decide si la pregunta necesita datos de Internet y, en ese caso,
     * devuelve las palabras clave para buscarla. Devuelve null si no hace
     * falta buscar (saludos, charla, práctica de idiomas, cálculos...).
     */
    suspend fun consultaDeBusqueda(pregunta: String, preguntaAnterior: String? = null): String? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val instruccion = """
                Decide si para responder a la pregunta del usuario hace falta consultar Internet:
                noticias, resultados deportivos, sucesos recientes, hechos concretos, personas,
                lugares, cifras o cualquier información actual que puedas no conocer.
                Si hace falta, responde SOLO con 2 a 6 palabras clave de búsqueda (nombres propios
                y el tema, sin palabras como "ayer" u "hoy"), en el idioma de la pregunta, sin comillas.
                Si el usuario escribe mal un nombre propio (equipo, persona, lugar), corrígelo a su
                forma correcta y conocida (por ejemplo "Fellenor" es "Feyenoord"; la Champions es la
                UEFA Champions League).
                Ante la duda sobre un hecho concreto, busca.
                Si claramente no hace falta (saludos, charla, práctica de idiomas, traducciones,
                opiniones, cálculos, preguntas sobre un documento adjunto), responde SOLO: NINGUNA
            """.trimIndent()
            val respuesta = engine.createConversation(
                ConversationConfig(systemInstruction = Contents.of(instruccion))
            ).use {
                val msg = if (preguntaAnterior.isNullOrBlank()) pregunta
                else "Pregunta anterior del usuario: $preguntaAnterior\nPregunta actual (puede referirse a la anterior, p. ej. \"amplía\" o \"¿y el otro equipo?\"): $pregunta"
                it.sendMessage(msg).toString().trim()
            }
            val linea = respuesta.lineSequence().firstOrNull()?.trim()?.trim('"', '\'', '*') ?: ""
            if (linea.isBlank() || linea.startsWith("NINGUNA", ignoreCase = true)) null
            else linea.take(100)
        }
    }

    /**
     * Cierra la conversación del Asistente IA para que el siguiente mensaje
     * empiece sin memoria de lo anterior. Se llama al borrar la conversación
     * desde la pantalla.
     */
    suspend fun resetAssistantConversation() = withContext(Dispatchers.IO) {
        mutex.withLock {
            assistantConversation?.close()
            assistantConversation = null
        }
    }

    /**
     * Transcribe un archivo de audio grabado con MediaRecorder, usando el
     * reconocimiento de voz nativo de Gemma 4 E2B. Sustituye por completo
     * al SpeechRecognizer del sistema operativo: no depende de qué motor
     * de voz haya elegido el fabricante del móvil (el problema detectado
     * en Samsung/One UI), porque todo el reconocimiento ocurre dentro del
     * propio modelo, 100% on-device.
     */
    suspend fun transcribe(audioFile: File, langName: String): String =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val systemInstruction = """
                    Transcribe fielmente el audio adjunto, hablado en $langName.
                    Responde ÚNICAMENTE con la transcripción exacta de lo dicho,
                    sin explicaciones, sin comillas y sin comentarios adicionales.
                """.trimIndent()
                val conversationConfig = ConversationConfig(
                    systemInstruction = Contents.of(systemInstruction),
                )
                engine.createConversation(conversationConfig).use { conversation ->
                    val contents = Contents.of(Content.AudioFile(audioFile.absolutePath))
                    conversation.sendMessage(contents).toString().trim()
                }
            }
        }

    /**
     * Transcribe el audio y lo traduce en UNA sola llamada al modelo (en
     * vez de dos), lo que recorta el tiempo de espera casi a la mitad.
     * Devuelve (texto original, traducción), o null si el modelo no
     * respetó el formato pedido; en ese caso quien llama puede recurrir
     * a transcribe() + translate().
     */
    /**
     * Modo intérprete: el audio está en UNO de los dos idiomas. El modelo
     * detecta en cuál, transcribe y traduce al otro, en una sola llamada.
     * Devuelve (original, traducción, idioma de origen detectado), o null si
     * el modelo no respetó el formato. idiomaOrigen es uno de los dos nombres
     * que se le pasan (en minúsculas), para que quien llama sepa la dirección.
     */
    suspend fun transcribeAndTranslateAuto(
        audioFile: File,
        langAName: String,
        langBName: String,
    ): InterpreteResultado? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val systemInstruction = """
                Eres un intérprete profesional simultáneo entre $langAName y $langBName.
                El audio adjunto está hablado en UNO de esos dos idiomas; detecta en cuál.
                Responde SIEMPRE exactamente con estas tres líneas y nada más:
                IDIOMA: <$langAName o $langBName, el idioma en que está hablado el audio>
                ORIGINAL: <transcripción exacta de lo dicho, en ese idioma>
                TRADUCCION: <traducción al OTRO idioma, sin explicaciones ni comillas>
                Traduce el SENTIDO, no palabra por palabra: usa la expresión natural que diría un nativo y evita traducciones literales de modismos y de verbos con varios significados.
                Si no se oye nada inteligible, responde únicamente: IDIOMA:
            """.trimIndent()
            val conversationConfig = ConversationConfig(
                systemInstruction = Contents.of(systemInstruction),
            )
            val respuesta = engine.createConversation(conversationConfig).use { conversation ->
                val contents = Contents.of(Content.AudioFile(audioFile.absolutePath))
                conversation.sendMessage(contents).toString().trim()
            }
            val regex = Regex(
                "IDIOMA:\\s*(.*?)\\s*ORIGINAL:\\s*(.*?)\\s*TRADUCCION:\\s*(.*)",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
            )
            val m = regex.find(respuesta)
            if (m == null) {
                // Sin nada inteligible: solo "IDIOMA:" (posiblemente vacío).
                if (respuesta.replace("IDIOMA:", "", ignoreCase = true).isBlank()) {
                    InterpreteResultado("", "", langAName)
                } else null
            } else {
                val idiomaDetectado = m.groupValues[1].trim().lowercase()
                // Normaliza al nombre exacto de uno de los dos idiomas.
                val origen = when {
                    idiomaDetectado.contains(langBName.lowercase()) ||
                        langBName.lowercase().contains(idiomaDetectado) && idiomaDetectado.isNotBlank() -> langBName
                    else -> langAName
                }
                InterpreteResultado(m.groupValues[2].trim(), m.groupValues[3].trim(), origen)
            }
        }
    }

    suspend fun transcribeAndTranslate(
        audioFile: File,
        fromLangName: String,
        toLangName: String,
    ): Pair<String, String>? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val systemInstruction = """
                Eres un traductor profesional simultáneo.
                El audio adjunto está hablado en $fromLangName.
                Responde SIEMPRE exactamente con estas dos líneas y nada más:
                ORIGINAL: <transcripción exacta de lo dicho, en $fromLangName>
                TRADUCCION: <traducción al $toLangName, sin explicaciones ni comillas>
                Traduce el SENTIDO, no palabra por palabra: usa la expresión natural que diría un nativo y evita traducciones literales de modismos y de verbos con varios significados (por ejemplo, «¿cómo te encuentras?» significa «¿cómo te sientes?»).
                Si no se oye nada inteligible, responde únicamente: ORIGINAL:
            """.trimIndent()
            val conversationConfig = ConversationConfig(
                systemInstruction = Contents.of(systemInstruction),
            )
            val respuesta = engine.createConversation(conversationConfig).use { conversation ->
                val contents = Contents.of(Content.AudioFile(audioFile.absolutePath))
                conversation.sendMessage(contents).toString().trim()
            }
            val regex = Regex(
                "ORIGINAL:\\s*(.*?)\\s*TRADUCCION:\\s*(.*)",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
            )
            val m = regex.find(respuesta)
            when {
                m != null -> Pair(m.groupValues[1].trim(), m.groupValues[2].trim())
                // Sin nada inteligible: solo "ORIGINAL:" vacío.
                respuesta.replace("ORIGINAL:", "", ignoreCase = true).isBlank() -> Pair("", "")
                else -> null
            }
        }
    }

    fun close() {
        assistantConversation?.close()
        if (::engine.isInitialized) {
            engine.close()
        }
    }
}
