package io.github.deepyc.power.ems;

import io.github.deepyc.power.control.StationSnapshot;

/** 策略层：只回答"现在应该出多少功率"，不关心怎么写寄存器、会不会被护栏拦。 */
public interface Strategy {

    String name();

    Decision decide(StationSnapshot s, Tariff.Span slot);
}
