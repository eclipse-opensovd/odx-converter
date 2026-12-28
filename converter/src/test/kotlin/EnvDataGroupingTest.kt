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
import dataformat.DOPType
import dataformat.EnvData
import dataformat.EnvDataDesc
import dataformat.NormalDOP
import dataformat.Param
import dataformat.ParamLengthInfoType
import dataformat.ParamType
import dataformat.PhysConst
import dataformat.SpecificDOPData
import dataformat.Structure
import dataformat.TableStruct
import dataformat.Value
import org.eclipse.persistence.jaxb.JAXBContextFactory
import org.junit.jupiter.api.io.TempDir
import schema.odx.ODX
import java.io.File
import java.io.StringReader
import java.util.logging.Logger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.xml.XMLConstants
import javax.xml.transform.stream.StreamSource
import javax.xml.validation.SchemaFactory
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class EnvDataGroupingTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `a variable length value references the rebased length key`() {
        val key =
            """
            <PARAM xsi:type="LENGTH-KEY" ID="key">
              <SHORT-NAME>Length</SHORT-NAME>
              <BYTE-POSITION>7</BYTE-POSITION>
              <DOP-REF ID-REF="u8"/>
            </PARAM>
            """.trimIndent()
        val env = convert(phys("Group", 5) + key + value("Data", 8, dop = "variable") + phys("Next", 12))
        val group = requireNotNull(env.params(0)).structure()
        val member = requireNotNull(group.params(1))
        assertThat(member.bytePosition).isEqualTo(2u)
        val data = requireNotNull(group.params(2)).specificData(Value()) as Value
        val dop = requireNotNull(data.dop).specificData(NormalDOP()) as NormalDOP
        val type = requireNotNull(dop.diagCodedType).specificData(ParamLengthInfoType()) as ParamLengthInfoType
        val referenced = requireNotNull(type.lengthKey)
        assertThat(referenced.shortName).isEqualTo(member.shortName)
        assertThat(referenced.bytePosition).isEqualTo(member.bytePosition)
    }

    @Test
    fun `table references use the rebased key even when declared before the key`() {
        val params =
            """
            <PARAM xsi:type="TABLE-STRUCT">
              <SHORT-NAME>ById</SHORT-NAME>
              <BYTE-POSITION>8</BYTE-POSITION>
              <TABLE-KEY-REF ID-REF="selector"/>
            </PARAM>
            <PARAM xsi:type="TABLE-KEY" ID="selector">
              <SHORT-NAME>Selector</SHORT-NAME>
              <BYTE-POSITION>7</BYTE-POSITION>
              <TABLE-REF ID-REF="table"/>
            </PARAM>
            <PARAM xsi:type="TABLE-STRUCT">
              <SHORT-NAME>ByName</SHORT-NAME>
              <BYTE-POSITION>9</BYTE-POSITION>
              <TABLE-KEY-SNREF SHORT-NAME="Selector"/>
            </PARAM>
            """.trimIndent()
        val env = convert(phys("Group", 5) + params + phys("Next", 10))
        val group = requireNotNull(env.params(0)).structure()
        assertThat(group.params(2)?.bytePosition).isEqualTo(2u)
        for (index in listOf(1, 3)) {
            val data = requireNotNull(group.params(index)).specificData(TableStruct()) as TableStruct
            assertThat(data.tableKey?.shortName).isEqualTo("Selector")
            assertThat(data.tableKey?.bytePosition).isEqualTo(2u)
        }
    }

    @Test
    fun `a two byte value cannot straddle the next DID`() {
        assertGroupingError(
            phys("First", 0) + value("Wide", 3, dop = "u16") + phys("Second", 4),
            "Wide extending into the next group",
        )
    }

    @Test
    fun `marker and nested structure widths must fit before the next DID`() {
        assertGroupingError(phys("First", 0) + phys("Second", 1), "First extending into the next group")
        assertGroupingError(
            phys("First", 5) + value("Nested", 7, dop = "nested") + phys("Second", 9),
            "Nested extending into the next group",
        )
    }

    @Test
    fun `implicit fields are checked when the preceding size is known`() {
        assertGroupingError(
            phys("First", 5) + value("Wide", null, dop = "u16") + phys("Second", 8),
            "Wide extending into the next group",
        )
    }

    @Test
    fun `bit offsets are included when checking the final byte of a group`() {
        val env = convert(phys("First", 0) + value("Flag", 2, 7, "bit") + phys("Second", 3))
        assertThat(requireNotNull(env.params(0)).structure().params(1)?.bitPosition).isEqualTo(7u)
        assertGroupingError(
            phys("First", 0) + value("Shifted", 2, 1, "u8") + phys("Second", 3),
            "Shifted extending into the next group",
        )
    }

    @Test
    fun `snapshot DIDs retain their values and distinct data layouts`() {
        val env =
            convert(
                phys("EngineData", 0, 0x1001) +
                    value("EngineSpeed", 2, dop = "u16") +
                    value("EngineLoad", 4) +
                    phys("TemperatureData", 5, 0x1002) +
                    value("CoolantTemperature", 7),
            )
        assertThat(env.dtcValuesLength).isEqualTo(1)
        assertThat(env.dtcValues(0)).isEqualTo(42u)
        assertThat(env.paramsLength).isEqualTo(2)
        val engine = requireNotNull(env.params(0)).snapshotGroup("EngineData", 0u, 0x1001)
        assertThat(engine.byteSize).isEqualTo(5u)
        assertThat(engine.paramsLength).isEqualTo(3)
        engine.assertValue(1, "EngineSpeed", 2u, "UInt16")
        engine.assertValue(2, "EngineLoad", 4u, "UInt8")

        val temperature = requireNotNull(env.params(1)).snapshotGroup("TemperatureData", 5u, 0x1002)
        assertThat(temperature.byteSize).isNull()
        assertThat(temperature.paramsLength).isEqualTo(2)
        temperature.assertValue(1, "CoolantTemperature", 2u, "UInt8")
    }

    @Test
    fun `repeated member names stay in separate groups and byte size includes padding`() {
        val env =
            convert(
                phys("First", 0, 0x1001) + value("Seconds", 2) +
                    phys("Latest", 5, 0x1002) + value("Seconds", 7),
            )
        assertThat(env.paramsLength).isEqualTo(2)
        val first = requireNotNull(env.params(0)).snapshotGroup("First", 0u, 0x1001)
        val latest = requireNotNull(env.params(1)).snapshotGroup("Latest", 5u, 0x1002)
        assertThat(first.byteSize).isEqualTo(5u)
        for (group in listOf(first, latest)) {
            assertThat(group.paramsLength).isEqualTo(2)
            group.assertValue(1, "Seconds", 2u, "UInt8")
        }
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
    fun `an implicit next marker leaves the previous group size unspecified`() {
        val env = convert(phys("First", 3, 0x1001) + value("Data", 5) + phys("Second", null, 0x1002))
        val first = requireNotNull(env.params(0)).snapshotGroup("First", 3u, 0x1001)
        assertThat(first.byteSize).isNull()
        first.assertValue(1, "Data", 2u, "UInt8")
        val second = requireNotNull(env.params(1))
        assertThat(second.bytePosition).isNull()
        assertThat(second.structure().params(0)?.bytePosition).isNull()
    }

    @Test
    fun `members before their marker are rejected`() {
        assertGroupingError(phys("Group", 4) + value("Before", 2), "cannot rebase byte position of Before")
    }

    @Test
    fun `explicit members with an unknown group origin are rejected`() {
        assertGroupingError(phys("Group", null) + value("Data", 2), "cannot rebase byte position of Data")
    }

    @Test
    fun `backwards group boundaries are rejected`() {
        assertGroupingError(phys("First", 4) + phys("Second", 2), "non-increasing byte position")
    }

    @Test
    fun `two markers at the same byte position are rejected`() {
        assertGroupingError(phys("First", 4) + phys("Second", 4), "non-increasing byte position")
    }

    @Test
    fun `members starting at or beyond the next group boundary are rejected`() {
        for (position in listOf(4, 5)) {
            assertGroupingError(
                phys("First", 0) + value("Outside", position) + phys("Second", 4),
                "Outside at or beyond the next group",
            )
        }
    }

    private fun assertGroupingError(
        params: String,
        reason: String,
    ) {
        val error = assertFailsWith<IllegalStateException> { convert(params) }
        val cause = assertIs<IllegalArgumentException>(generateSequence<Throwable>(error) { it.cause }.last())
        assertThat(cause.message.orEmpty()).contains("ENV-DATA Environment group")
        assertThat(cause.message.orEmpty()).contains(reason)
    }

    private fun Param.snapshotGroup(
        name: String,
        position: UInt,
        did: Int,
    ): Structure {
        assertThat(shortName).isEqualTo(name)
        assertThat(bytePosition).isEqualTo(position)
        assertThat((specificData(Value()) as Value).dop?.dopType).isEqualTo(DOPType.STRUCTURE)
        val group = structure()
        val marker = requireNotNull(group.params(0))
        assertThat(marker.shortName).isEqualTo(name)
        assertThat(marker.paramType).isEqualTo(ParamType.PHYS_CONST)
        assertThat(marker.bytePosition).isEqualTo(0u)
        val constant = marker.specificData(PhysConst()) as PhysConst
        assertThat(constant.physConstantValue).isEqualTo(did.toString())
        assertThat(constant.dop?.shortName).isEqualTo("UInt16")
        return group
    }

    private fun Structure.assertValue(
        index: Int,
        name: String,
        position: UInt,
        dopName: String,
    ) {
        val member = requireNotNull(params(index))
        assertThat(member.paramType).isEqualTo(ParamType.VALUE)
        assertThat(member.shortName).isEqualTo(name)
        assertThat(member.bytePosition).isEqualTo(position)
        assertThat((member.specificData(Value()) as Value).dop?.shortName).isEqualTo(dopName)
    }

    private fun Param.structure(): Structure {
        assertThat(paramType).isEqualTo(ParamType.VALUE)
        val dop = requireNotNull((specificData(Value()) as Value).dop)
        assertThat(dop.specificDataType).isEqualTo(SpecificDOPData.Structure)
        return dop.specificData(Structure()) as Structure
    }

    private fun phys(
        name: String,
        position: Int?,
        did: Int = 0x1000,
    ): String =
        """
        <PARAM xsi:type="PHYS-CONST" SEMANTIC="DATA">
          <SHORT-NAME>$name</SHORT-NAME>
          ${position?.let { "<BYTE-POSITION>$it</BYTE-POSITION>" }.orEmpty()}
          <PHYS-CONSTANT-VALUE>$did</PHYS-CONSTANT-VALUE>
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
        schema.newValidator().validate(StreamSource(StringReader(xml)))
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

    private companion object {
        val schema =
            SchemaFactory
                .newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI)
                .newSchema(requireNotNull(EnvDataGroupingTest::class.java.getResource("/schema/odx_2_2_0.xsd")))
    }
}
