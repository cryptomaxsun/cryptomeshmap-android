
package com.cryptomeshmap.app;

import java.util.Arrays;

/** MeshCore commands for a single read-only telemetry request. */
final class CompanionTelemetryProtocol {
    interface Link {
        void send(byte[] frame, long timeoutMs);
        void extendTimeout(long timeoutMs);
        void askPassword();
        void finished(Integer voltageMv, Double temperatureC, WeatherReading weather, String error);
    }

    static final class WeatherReading {
        Double temperatureC;
        Double humidityPercent;
        Double pressureHpa;

        boolean isComplete() {
            return temperatureC != null && pressureHpa != null;
        }
    }

    private enum Stage { IDENTIFY, BATTERY, SELF_SENSORS, STATUS, SENSORS, LOGIN, PASSWORD, DONE }

    private final byte[] target;
    private final Link link;
    private Stage stage = Stage.IDENTIFY;
    private Integer voltageMv;
    private Double temperatureC;
    private WeatherReading weather;
    private boolean legacy;
    private boolean remoteReplied;
    private boolean loginAttempted;
    private boolean passwordAttempted;
    private byte[] tag;

    CompanionTelemetryProtocol(String publicKey, Link link) {
        target = new byte[32];
        for (int i = 0; i < target.length; i++) {
            target[i] = (byte) Integer.parseInt(publicKey.substring(i * 2, i * 2 + 2), 16);
        }
        this.link = link;
    }

    void start() {
        link.send(new byte[]{1, 0, 0, 0, 0, 0, 0, 0, 'C', 'M', 'M'}, 8000);
    }

    void receive(byte[] frame) {
        if (frame.length == 0 || stage == Stage.DONE) return;
        int type = frame[0] & 0xff;
        switch (stage) {
            case IDENTIFY:
                if (type == 5 && frame.length >= 36) {
                    if (matches(frame, 4, target, target.length)) {
                        stage = Stage.BATTERY;
                        link.send(new byte[]{20}, 5000);
                    } else {
                        requestRemote(Stage.STATUS);
                    }
                } else if (type == 1) {
                    finish("protocol");
                }
                break;
            case BATTERY:
                if (type == 12 && frame.length >= 3) {
                    setVoltage(littleEndian16(frame, 1));
                    requestSelfSensors();
                } else if (type == 1) {
                    requestSelfSensors();
                }
                break;
            case SELF_SENSORS:
                if (type == 0x8b && frame.length >= 8 &&
                        (matches(frame, 2, target, 6) || matches(frame, 2, new byte[6], 6))) {
                    readSensors(frame, 8);
                    finish(null);
                } else if (type == 1) {
                    finish(null);
                }
                break;
            case STATUS:
            case SENSORS:
                receiveRemote(frame, type);
                break;
            case LOGIN:
                receiveLogin(frame, type);
                break;
            default:
                break;
        }
    }

    void timeout() {
        switch (stage) {
            case IDENTIFY: finish("protocol"); break;
            case BATTERY: requestSelfSensors(); break;
            case STATUS: requestRemote(Stage.SENSORS); break;
            case SELF_SENSORS: finish(null); break;
            case SENSORS: completeRemote(); break;
            case LOGIN: loginUnconfirmed(); break;
            case PASSWORD: finish("login_unconfirmed"); break;
            default: break;
        }
    }

    private void requestSelfSensors() {
        stage = Stage.SELF_SENSORS;
        link.send(new byte[]{39, 0, 0, 0}, 5000);
    }

    private void requestRemote(Stage next) {
        stage = next;
        tag = null;
        // Legacy telemetry uses three reserved bytes before the key.
        // The binary sensor request includes four reserved bytes after the request type.
        int size = next == Stage.STATUS ? (legacy ? 33 : 34) : (legacy ? 36 : 38);
        byte[] command = new byte[size];
        command[0] = (byte) (legacy ? (next == Stage.STATUS ? 27 : 39) : 50);
        System.arraycopy(target, 0, command, legacy && next == Stage.SENSORS ? 4 : 1, target.length);
        if (!legacy) command[33] = (byte) (next == Stage.STATUS ? 1 : 3);
        link.send(command, 12000);
    }

    private void receiveRemote(byte[] frame, int type) {
        if (type == 1) {
            int reason = frame.length > 1 ? frame[1] & 0xff : 0;
            if (reason == 2) {
                finish("contact_missing");
            } else if (!legacy && (reason == 0 || reason == 1 || reason == 6)) {
                legacy = true;
                requestRemote(stage);
            } else if (reason != 0 && reason != 1 && reason != 6) {
                finish(voltageMv == null ? "radio_request_rejected" : null);
            } else {
                timeout();
            }
            return;
        }
        if (type == 6 && frame.length >= 10) {
            if (!legacy) tag = Arrays.copyOfRange(frame, 2, 6);
            extendRadioTimeout(frame);
            return;
        }
        int offset;
        if (legacy) {
            if (type != (stage == Stage.STATUS ? 0x87 : 0x8b)
                    || !matches(frame, 2, target, 6)) return;
            offset = 8;
        } else {
            if (type != 0x8c || tag == null || !matches(frame, 2, tag, tag.length)) return;
            offset = 6;
        }

        if (stage == Stage.STATUS) {
            if (frame.length < offset + 2) return;
            remoteReplied = true;
            setVoltage(littleEndian16(frame, offset));
            requestRemote(Stage.SENSORS);
        } else {
            remoteReplied = true;
            readSensors(frame, offset);
            completeRemote();
        }
    }

    private void completeRemote() {
        if (remoteReplied) finish(null);
        else if (loginAttempted) finish("radio_timeout");
        else sendLogin(new byte[0]);
    }

    private void sendLogin(byte[] password) {
        stage = Stage.LOGIN;
        loginAttempted = true;
        byte[] command = new byte[33 + password.length];
        command[0] = 26;
        System.arraycopy(target, 0, command, 1, target.length);
        System.arraycopy(password, 0, command, 33, password.length);
        link.send(command, 12000);
    }

    void providePassword(byte[] password) {
        if (stage != Stage.PASSWORD) return;
        passwordAttempted = true;
        sendLogin(password);
    }

    private void receiveLogin(byte[] frame, int type) {
        if (type == 6 && frame.length >= 10) {
            extendRadioTimeout(frame);
        } else if (type == 0x85 && matches(frame, 2, target, 6)) {
            requestRemote(Stage.STATUS);
        } else if (type == 0x86 && matches(frame, 2, target, 6)) {
            loginUnconfirmed();
        } else if (type == 1) {
            int reason = frame.length > 1 ? frame[1] & 0xff : 0;
            finish(reason == 2 ? "contact_missing" : "radio_request_rejected");
        }
    }

    private void loginUnconfirmed() {
        if (passwordAttempted) {
            finish("login_unconfirmed");
        } else {
            stage = Stage.PASSWORD;
            link.extendTimeout(90000);
            link.askPassword();
        }
    }

    private void extendRadioTimeout(byte[] frame) {
        long suggested = (frame[6] & 255L) | ((frame[7] & 255L) << 8)
                | ((frame[8] & 255L) << 16) | ((frame[9] & 255L) << 24);
        link.extendTimeout(Math.min(30000, Math.max(12000, suggested + 3000)));
    }

    private void setVoltage(int millivolts) {
        if (millivolts > 0 && millivolts <= 65535) voltageMv = millivolts;
    }

    private void readSensors(byte[] frame, int offset) {
        WeatherReading[] external = new WeatherReading[256];
        while (offset + 2 <= frame.length) {
            int channel = frame[offset++] & 0xff;
            int type = frame[offset++] & 0xff;
            int size = sensorSize(type);
            if (size == 0 || offset + size > frame.length) break;
            if (channel == 0) {
                offset += size;
                continue;
            }
            if (channel == 1 && type == 103) {
                double value = (short) bigEndian16(frame, offset) / 10.0;
                if (value >= -100 && value <= 150) temperatureC = value;
            } else if (channel == 1 && type == 116 && voltageMv == null) {
                setVoltage(bigEndian16(frame, offset) * 10);
            } else if (channel > 1 && (type == 103 || type == 104 || type == 115)) {
                WeatherReading reading = external[channel];
                if (reading == null) external[channel] = reading = new WeatherReading();
                if (type == 103) {
                    double value = (short) bigEndian16(frame, offset) / 10.0;
                    if (value >= -40 && value <= 85) reading.temperatureC = value;
                } else if (type == 104) {
                    double value = (frame[offset] & 255) / 2.0;
                    if (value <= 100) reading.humidityPercent = value;
                } else {
                    double value = bigEndian16(frame, offset) / 10.0;
                    if (value >= 300 && value <= 1100) reading.pressureHpa = value;
                }
            }
            offset += size;
        }
        for (WeatherReading reading : external) {
            if (reading != null && reading.isComplete()) {
                weather = reading;
                break;
            }
        }
    }

    private static int sensorSize(int type) {
        switch (type) {
            case 0: case 1: case 102: case 104: case 120: case 142: return 1;
            case 2: case 3: case 101: case 103: case 115: case 116: case 117:
            case 121: case 125: case 128: case 132: return 2;
            case 122: case 135: return 3;
            case 100: case 118: case 130: case 131: case 133: return 4;
            case 113: case 134: return 6;
            case 136: return 9;
            default: return 0;
        }
    }

    private static int littleEndian16(byte[] bytes, int offset) {
        return (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
    }

    private static int bigEndian16(byte[] bytes, int offset) {
        return ((bytes[offset] & 255) << 8) | (bytes[offset + 1] & 255);
    }

    private static boolean matches(byte[] frame, int offset, byte[] expected, int size) {
        if (frame.length < offset + size) return false;
        for (int i = 0; i < size; i++) {
            if (frame[offset + i] != expected[i]) return false;
        }
        return true;
    }

    private void finish(String error) {
        stage = Stage.DONE;
        link.finished(voltageMv, temperatureC, weather,
                error != null ? error : voltageMv == null && temperatureC == null && weather == null ? "no_readings" : null);
    }
}
