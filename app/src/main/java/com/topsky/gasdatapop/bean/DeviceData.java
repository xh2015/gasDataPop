package com.topsky.gasdatapop.bean;

public class DeviceData {
    private String name;
    private String unit;
    private float value;
    private int decimalPlaces;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getUnit() {
        return unit;
    }

    public void setUnit(String unit) {
        this.unit = unit;
    }

    public float getValue() {
        return value;
    }

    public void setValue(float value) {
        this.value = value;
    }

    public int getDecimalPlaces() {
        return decimalPlaces;
    }

    public void setDecimalPlaces(int decimalPlaces) {
        this.decimalPlaces = decimalPlaces;
    }

    public String getDisplayValue() {
        if (decimalPlaces <= 0) {
            return String.valueOf(Math.round(value));
        }
        String format = "%." + decimalPlaces + "f";
        return String.format(format, value);
    }
}