package mx.edu.orizaba.nahuatlcorpus.recording

import kotlin.system.exitProcess
import mx.edu.orizaba.nahuatlcorpus.recording.config.runAudioMigration
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class RecordingServiceApplication

fun main(args: Array<String>) {
    if (args.size == 1 && args.first().startsWith("--audio-migration=")) {
        exitProcess(runAudioMigration(args.first().substringAfter("=")))
    }
    runApplication<RecordingServiceApplication>(*args)
}
