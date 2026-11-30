package org.arghyam.jalsoochak.telemetry.channel;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ReadingChannelTest {

    @Test
    void fromChannelValue_nullOrBlank_defaultsToBfm() {
        assertThat(ReadingChannel.fromChannelValue(null)).isEqualTo(ReadingChannel.BFM);
        assertThat(ReadingChannel.fromChannelValue("   ")).isEqualTo(ReadingChannel.BFM);
    }

    @Test
    void fromChannelValue_matchesCanonicalShortCodeCaseInsensitively() {
        assertThat(ReadingChannel.fromChannelValue("BFM")).isEqualTo(ReadingChannel.BFM);
        assertThat(ReadingChannel.fromChannelValue("elm")).isEqualTo(ReadingChannel.ELM);
        assertThat(ReadingChannel.fromChannelValue(" PDU ")).isEqualTo(ReadingChannel.PDU);
        assertThat(ReadingChannel.fromChannelValue("IOT")).isEqualTo(ReadingChannel.IOT);
        assertThat(ReadingChannel.fromChannelValue("MAN")).isEqualTo(ReadingChannel.MAN);
    }

    @Test
    void fromChannelValue_matchesLegacyLabels() {
        assertThat(ReadingChannel.fromChannelValue("Electric Meter")).isEqualTo(ReadingChannel.ELM);
        assertThat(ReadingChannel.fromChannelValue("Pump Duration")).isEqualTo(ReadingChannel.PDU);
        assertThat(ReadingChannel.fromChannelValue("Manual Reading")).isEqualTo(ReadingChannel.MAN);
    }

    @Test
    void fromChannelValue_unrecognised_defaultsToBfm() {
        assertThat(ReadingChannel.fromChannelValue("something-else")).isEqualTo(ReadingChannel.BFM);
    }

    @Test
    void codes_areStableAndDistinct() {
        assertThat(ReadingChannel.BFM.getCode()).isEqualTo(1);
        assertThat(ReadingChannel.ELM.getCode()).isEqualTo(2);
        assertThat(ReadingChannel.PDU.getCode()).isEqualTo(3);
        assertThat(ReadingChannel.IOT.getCode()).isEqualTo(4);
        assertThat(ReadingChannel.MAN.getCode()).isEqualTo(5);
    }

    @Test
    void fromCode_mapsEveryChannelsCodeBack() {
        for (ReadingChannel channel : ReadingChannel.values()) {
            assertThat(ReadingChannel.fromCode(channel.getCode())).isEqualTo(channel);
        }
    }

    @Test
    void fromCode_nullOrUnknown_defaultsToBfm() {
        assertThat(ReadingChannel.fromCode(null)).isEqualTo(ReadingChannel.BFM);
        assertThat(ReadingChannel.fromCode(99)).isEqualTo(ReadingChannel.BFM);
    }

    @Test
    void isDeclared_onlyForANonBlankValue() {
        assertThat(ReadingChannel.isDeclared(null)).isFalse();
        assertThat(ReadingChannel.isDeclared("")).isFalse();
        assertThat(ReadingChannel.isDeclared("   ")).isFalse();
        assertThat(ReadingChannel.isDeclared("BFM")).isTrue();
        assertThat(ReadingChannel.isDeclared("nonsense")).isTrue();
    }

    @Test
    void parseStrict_acceptsEveryCanonicalCodeTrimmedAndCaseInsensitively() {
        for (ReadingChannel channel : ReadingChannel.values()) {
            assertThat(ReadingChannel.parseStrict(channel.name())).contains(channel);
            assertThat(ReadingChannel.parseStrict(channel.name().toLowerCase())).contains(channel);
            assertThat(ReadingChannel.parseStrict("  " + channel.name() + "  ")).contains(channel);
        }
    }

    @Test
    void parseStrict_rejectsNullAndBlank() {
        assertThat(ReadingChannel.parseStrict(null)).isEmpty();
        assertThat(ReadingChannel.parseStrict("")).isEmpty();
        assertThat(ReadingChannel.parseStrict("   ")).isEmpty();
    }

    @Test
    void parseStrict_rejectsUnsupportedValuesInsteadOfDefaultingToBfm() {
        assertThat(ReadingChannel.parseStrict("something-else")).isEmpty();
        assertThat(ReadingChannel.parseStrict("BF")).isEmpty();
        assertThat(ReadingChannel.parseStrict("BFMX")).isEmpty();
    }

    @Test
    void parseStrict_rejectsTheLegacyLabelsThatFromChannelValueAccepts() {
        // The tolerance in fromChannelValue exists for free-form values already stored in
        // user_channel_preference. An API caller declares a channel from a published list, so the
        // same tolerance there would turn a typo into a silent BFM reading.
        assertThat(ReadingChannel.fromChannelValue("Electric Meter")).isEqualTo(ReadingChannel.ELM);
        assertThat(ReadingChannel.parseStrict("Electric Meter")).isEmpty();
    }

    @Test
    void allowedValues_listsEveryCanonicalCode() {
        assertThat(ReadingChannel.allowedValues()).isEqualTo("BFM, ELM, PDU, IOT, MAN");
    }

    @Test
    void isUnsupportedDeclaration_onlyForADeclaredValueOutsideTheCanonicalSet() {
        assertThat(ReadingChannel.isUnsupportedDeclaration("BFMX")).isTrue();
        assertThat(ReadingChannel.isUnsupportedDeclaration("Electric Meter")).isTrue();
        assertThat(ReadingChannel.isUnsupportedDeclaration("pdu")).isFalse();
        // Not declared is not unsupported — it falls back to the stored preference.
        assertThat(ReadingChannel.isUnsupportedDeclaration(null)).isFalse();
        assertThat(ReadingChannel.isUnsupportedDeclaration("   ")).isFalse();
    }

    @Test
    void unsupportedDeclarationMessage_namesTheAllowedSetAndNothingTheCallerSent() {
        assertThat(ReadingChannel.unsupportedDeclarationMessage())
                .isEqualTo("Unsupported channel. Allowed values are: BFM, ELM, PDU, IOT, MAN");
    }

    @Test
    void storedUnit_onTheStandardRegisterIsTheStandardUnit() {
        for (ReadingChannel channel : ReadingChannel.values()) {
            assertThat(channel.storedUnit(MeterRegister.STANDARD)).isEqualTo(channel.standardUnit());
        }
    }

    @Test
    void storedUnit_onTheApparentEnergyRegisterIsKvahForElmOnly() {
        assertThat(ReadingChannel.ELM.storedUnit(MeterRegister.APPARENT_ENERGY))
                .contains(ReadingUnit.KILOVOLT_AMPERE_HOUR);
        assertThat(ReadingChannel.BFM.storedUnit(MeterRegister.APPARENT_ENERGY)).isEqualTo(Optional.empty());
        assertThat(ReadingChannel.PDU.storedUnit(MeterRegister.APPARENT_ENERGY)).isEqualTo(Optional.empty());
        assertThat(ReadingChannel.IOT.storedUnit(MeterRegister.APPARENT_ENERGY)).isEqualTo(Optional.empty());
    }

    @Test
    void supportsImageReading_onlyForTheMeterChannels() {
        assertThat(ReadingChannel.BFM.supportsImageReading()).isTrue();
        assertThat(ReadingChannel.ELM.supportsImageReading()).isTrue();
        assertThat(ReadingChannel.PDU.supportsImageReading()).isFalse();
        assertThat(ReadingChannel.IOT.supportsImageReading()).isFalse();
        assertThat(ReadingChannel.MAN.supportsImageReading()).isFalse();
    }

    @Test
    void isCumulative_onlyForTheMeterChannels() {
        assertThat(ReadingChannel.BFM.isCumulative()).isTrue();
        assertThat(ReadingChannel.ELM.isCumulative()).isTrue();
        assertThat(ReadingChannel.PDU.isCumulative()).isFalse();
        assertThat(ReadingChannel.IOT.isCumulative()).isFalse();
        assertThat(ReadingChannel.MAN.isCumulative()).isFalse();
    }
}
