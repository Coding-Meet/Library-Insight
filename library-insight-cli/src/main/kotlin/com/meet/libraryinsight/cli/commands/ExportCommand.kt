package com.meet.libraryinsight.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.file
import com.meet.libraryinsight.cli.DatabaseHelper
import com.meet.libraryinsight.export.JsonExporter
import com.meet.libraryinsight.export.MarkdownExportOptions
import com.meet.libraryinsight.export.MarkdownExporter
import java.io.File

enum class ExportFormat {
    JSON, MARKDOWN
}

class ExportCommand : CliktCommand(
    name = "export",
    help = "Export the saved library index to JSON or Markdown format."
) {
    val format by argument(help = "Output format").enum<ExportFormat>()
    val outputFile by argument(help = "Output file path (defaults to build/API_REFERENCE.md or build/library-insight-index.json; use '-' to print to stdout)").file().optional()

    val db by option(
        "--db",
        help = "Index database JSON file path to read from"
    ).file().default(File("build/library-insight-index.json"))

    val compact by option(
        "--compact",
        help = "Emit compact signature-only Markdown optimized for LLM / web AI context (Markdown only)"
    ).flag(default = false)

    val includeInternal by option(
        "--include-internal",
        help = "Include internal and private declarations and .internal packages (Markdown only)"
    ).flag(default = false)

    val raw by option(
        "--raw",
        help = "Disable all Markdown filtering (includes internal, private, synthetic, and boilerplate symbols)"
    ).flag(default = false)

    override fun run() {
        val index = DatabaseHelper.loadIndex(db)
        if (index == null) {
            echo("Error: Index database file not found or corrupted at ${db.absolutePath}. Please run 'scan' first.", err = true)
            return
        }

        val outputContent = when (format) {
            ExportFormat.JSON -> JsonExporter.export(index)
            ExportFormat.MARKDOWN -> MarkdownExporter.export(
                index,
                MarkdownExportOptions(
                    publicOnly = !raw && !includeInternal,
                    includeSynthetic = raw,
                    compact = compact
                )
            )
        }

        val file = outputFile ?: when (format) {
            ExportFormat.JSON -> File("build/library-insight-index.json")
            ExportFormat.MARKDOWN -> File("build/API_REFERENCE.md")
        }

        if (file.name == "-") {
            echo(outputContent)
        } else {
            try {
                file.parentFile?.mkdirs()
                file.writeText(outputContent)
                echo("Exported ${format} to: ${file.absolutePath}", err = true)
            } catch (e: Exception) {
                echo("Error writing export file: ${e.message}", err = true)
            }
        }
    }
}
