package com.tariffhelper.agreement;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TariffRegisterTest {

    private final TariffRegister register = new TariffRegister();
    private final AgreementRepository agreements = new AgreementRepository();

    @Test
    void loadsOneRowPerAgreementGroupWithTheTextColumnsFilledIn() {
        assertThat(register.findAll()).hasSize(15).allSatisfy(e -> {
            assertThat(e.id()).isNotBlank();
            assertThat(e.navn()).isNotBlank();
            assertThat(e.hvemOmfattes()).isNotBlank();
            assertThat(e.avtaleparter()).isNotBlank();
            assertThat(e.typiskeArbeidsgivere()).isNotBlank();
            assertThat(e.typiskeYrker()).isNotBlank();
        });
    }

    @Test
    void keepsNorwegianLettersAndFindsARowById() {
        assertThat(register.findById("KS-2026")).hasValueSatisfying(e -> {
            assertThat(e.agreementId()).isEqualTo("ks-hta");
            assertThat(e.hvemOmfattes()).contains("Ansatte hos kommuner").contains("KS-området");
        });
        assertThat(register.findById("ks-2026")).isEmpty();
        assertThat(register.findById("nope")).isEmpty();
    }

    @Test
    void everyMappedAgreementIdIsAnAgreementFile() {
        register.findAll().stream().map(TariffRegister.Entry::agreementId).filter(java.util.Objects::nonNull)
                .forEach(id -> assertThat(agreements.findById(id)).as(id).isPresent());
    }

    @Test
    void everyRegisterRowMapsToAnAgreementFile() {
        assertThat(register.findAll()).allSatisfy(e -> assertThat(e.agreementId()).as(e.id()).isNotNull());
    }

    @Test
    void everyModelledAgreementCanBeReachedFromTheRegister() {
        agreements.findAll().forEach(a -> assertThat(register.findAll())
                .as(a.id()).anyMatch(e -> a.id().equals(e.agreementId())));
    }
}
