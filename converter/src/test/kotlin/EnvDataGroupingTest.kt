/*
 * Copyright (c) 2026 The Contributors to Eclipse OpenSOVD (see CONTRIBUTORS)
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information regarding copyright ownership.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Apache License Version 2.0 which is available at
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * SPDX-License-Identifier: Apache-2.0
 */

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import dataformat.EnvData
import dataformat.EnvDataDesc
import dataformat.Param
import dataformat.ParamType
import dataformat.PhysConst
import dataformat.SpecificDOPData
import dataformat.Structure
import dataformat.Value
import org.eclipse.persistence.jaxb.JAXBContextFactory
import org.junit.jupiter.api.io.TempDir
import schema.odx.ODX
import java.io.File
import java.util.logging.Logger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertFailsWith

class EnvDataGroupingTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `groups include their marker and end before the next marker`() {
        val env = convert(phys("First", 0) + value("Seconds", 2) + phys("Latest", 5) + value("Seconds", 7))
        assertThat(env.paramsLength).isEqualTo(2)
        val first = requireNotNull(env.params(0))
        val latest = requireNotNull(env.params(1))
        assertThat(first.shortName).isEqualTo("First")
        assertThat(latest.shortName).isEqualTo("Latest")
        assertThat(first.bytePosition).isEqualTo(0u)
        assertThat(latest.bytePosition).isEqualTo(5u)
        val group = first.structure()
        assertThat(group.byteSize).isEqualTo(5u)
        assertThat(group.paramsLength).isEqualTo(2)
        val marker = requireNotNull(group.params(0))
        assertThat(marker.shortName).isEqualTo("First")
        assertThat(marker.paramType).isEqualTo(ParamType.PHYS_CONST)
        assertThat(marker.bytePosition).isEqualTo(0u)
        val constant = marker.specificData(PhysConst()) as PhysConst
        assertThat(constant.physConstantValue).isEqualTo("4096")
        assertThat(group.params(1)?.shortName).isEqualTo("Seconds")
        assertThat(group.params(1)?.bytePosition).isEqualTo(2u)
        assertThat(latest.structure().params(1)?.shortName).isEqualTo("Seconds")
        assertThat(latest.structure().params(1)?.bytePosition).isEqualTo(2u)
        assertThat(latest.structure().byteSize).isNull()
    }

    @Test
    fun `leading fields remain flat and nonzero group positions are rebased`() {
        val env = convert(value("Prefix", 0) + phys("Group", 3) + value("Data", 5) + value("Implicit", null))
        assertThat(env.paramsLength).isEqualTo(2)
        assertThat(env.params(0)?.shortName).isEqualTo("Prefix")
        assertThat(env.params(0)?.bytePosition).isEqualTo(0u)
        val wrapper = requireNotNull(env.params(1))
        assertThat(wrapper.bytePosition).isEqualTo(3u)
        val group = wrapper.structure()
        assertThat(group.params(0)?.bytePosition).isEqualTo(0u)
        assertThat(group.params(1)?.bytePosition).isEqualTo(2u)
        assertThat(group.params(2)?.bytePosition).isNull()
    }

    @Test
    fun `shared-byte bit fields keep their positions`() {
        val env = convert(phys("Flags", 4) + value("FlagA", 6, 0, "bit") + value("FlagB", 6, 3, "bit"))
        val group = requireNotNull(env.params(0)).structure()
        assertThat(group.params(1)?.bytePosition).isEqualTo(2u)
        assertThat(group.params(1)?.bitPosition).isEqualTo(0u)
        assertThat(group.params(2)?.bytePosition).isEqualTo(2u)
        assertThat(group.params(2)?.bitPosition).isEqualTo(3u)
    }

    @Test
    fun `nested structures retain their own coordinate system and constants`() {
        val env = convert(phys("Group", 4) + value("Nested", 6, dop = "nested"))
        val group = requireNotNull(env.params(0)).structure()
        val nested = requireNotNull(group.params(1))
        assertThat(nested.bytePosition).isEqualTo(2u)
        val fields = nested.structure()
        assertThat(fields.paramsLength).isEqualTo(2)
        assertThat(fields.params(0)?.paramType).isEqualTo(ParamType.PHYS_CONST)
        assertThat(fields.params(0)?.bytePosition).isEqualTo(0u)
        assertThat(fields.params(1)?.bytePosition).isEqualTo(2u)
    }

    @Test
    fun `env data without markers is unchanged`() {
        val env = convert(value("A", 0) + value("B", 2) + value("C", null))
        assertThat(env.paramsLength).isEqualTo(3)
        assertThat(env.params(0)?.shortName).isEqualTo("A")
        assertThat(env.params(0)?.bytePosition).isEqualTo(0u)
        assertThat(env.params(1)?.bytePosition).isEqualTo(2u)
        assertThat(env.params(2)?.bytePosition).isNull()
    }

    @Test
    fun `implicit groups and consecutive markers preserve order`() {
        val env = convert(phys("First", null) + phys("Second", null) + value("Data", null))
        assertThat(env.paramsLength).isEqualTo(2)
        assertThat(env.params(0)?.bytePosition).isNull()
        assertThat(requireNotNull(env.params(0)).structure().paramsLength).isEqualTo(1)
        val second = requireNotNull(env.params(1)).structure()
        assertThat(second.paramsLength).isEqualTo(2)
        assertThat(second.params(0)?.bytePosition).isNull()
        assertThat(second.params(1)?.bytePosition).isNull()
    }

    @Test
    fun `members before their marker are rejected`() {
        val error = assertFailsWith<Exception> { convert(phys("Group", 4) + value("Before", 2)) }
        assertThat(error.causeMessages()).contains("Group")
        assertThat(error.causeMessages()).contains("byte position")
    }

    @Test
    fun `explicit members with an unknown group origin are rejected`() {
        val error = assertFailsWith<Exception> { convert(phys("Group", null) + value("Data", 2)) }
        assertThat(error.causeMessages()).contains("byte position")
    }

    @Test
    fun `backwards group boundaries are rejected`() {
        assertFailsWith<Exception> { convert(phys("First", 4) + phys("Second", 2)) }
    }

    @Test
    fun `members beyond the next group boundary are rejected`() {
        assertFailsWith<Exception> { convert(phys("First", 0) + value("Outside", 5) + phys("Second", 4)) }
    }

    private fun Throwable.causeMessages(): String = generateSequence(this) { it.cause }.joinToString { it.message.orEmpty() }

    private fun Param.structure(): Structure {
        assertThat(paramType).isEqualTo(ParamType.VALUE)
        val dop = requireNotNull((specificData(Value()) as Value).dop)
        assertThat(dop.specificDataType).isEqualTo(SpecificDOPData.Structure)
        return dop.specificData(Structure()) as Structure
    }

    private fun phys(
        name: String,
        position: Int?,
    ): String =
        """
        <PARAM xsi:type="PHYS-CONST" SEMANTIC="DATA">
          <SHORT-NAME>$name</SHORT-NAME>
          ${position?.let { "<BYTE-POSITION>$it</BYTE-POSITION>" }.orEmpty()}
          <PHYS-CONSTANT-VALUE>4096</PHYS-CONSTANT-VALUE>
          <DOP-REF ID-REF="u16"/>
        </PARAM>
        """.trimIndent()

    private fun value(
        name: String,
        position: Int?,
        bit: Int? = null,
        dop: String = "u8",
    ): String =
        """
        <PARAM xsi:type="VALUE" SEMANTIC="DATA">
          <SHORT-NAME>$name</SHORT-NAME>
          ${position?.let { "<BYTE-POSITION>$it</BYTE-POSITION>" }.orEmpty()}
          ${bit?.let { "<BIT-POSITION>$it</BIT-POSITION>" }.orEmpty()}
          <DOP-REF ID-REF="$dop"/>
        </PARAM>
        """.trimIndent()

    private fun convert(params: String): EnvData {
        val xml =
            requireNotNull(javaClass.getResource("/synthetic-odx-env-data/env-data.odx-d"))
                .readText()
                .replace("<!-- ENV_DATA_PARAMETERS -->", params)
        val pdx = File(tempDir, "env.pdx")
        ZipOutputStream(pdx.outputStream()).use {
            it.putNextEntry(ZipEntry("env.odx-d"))
            it.write(xml.toByteArray())
            it.closeEntry()
        }
        val mdd = File(tempDir, "env.mdd")
        val context = JAXBContextFactory.createContext(arrayOf(ODX::class.java), null)
        FileConverter(Logger.getLogger("env-grouping-test"), context)
            .convert(pdx, mdd, ConverterOptions(), mutableListOf())
        val ecu = readMddEcuData(mdd)
        val layer = requireNotNull(ecu.variants(0)?.diagLayer)
        val service = requireNotNull(layer.diagServices(0))
        val outside = requireNotNull(service.request?.params(0))
        assertThat(outside.shortName).isEqualTo("OutsideMarker")
        assertThat(outside.paramType).isEqualTo(ParamType.PHYS_CONST)
        assertThat(outside.bytePosition).isEqualTo(2u)
        val envParam = requireNotNull(service.posResponses(0)?.params(1))
        val descDop = requireNotNull((envParam.specificData(Value()) as Value).dop)
        val desc = descDop.specificData(EnvDataDesc()) as EnvDataDesc
        return requireNotNull(desc.envDatas(0)).specificData(EnvData()) as EnvData
    }
}
