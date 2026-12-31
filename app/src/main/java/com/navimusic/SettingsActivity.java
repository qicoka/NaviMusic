package com.navimusic;

import android.content.Intent;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Bundle;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.concurrent.Executors;

public class SettingsActivity extends android.app.Activity {
    private EditText apiInput;
    private EditText tokenInput;
    private Spinner gaplessSpinner;
    private boolean gaplessReady = false;
    private SeekBar fadeOutSeek;
    private SeekBar fadeInSeek;
    private TextView fadeOutValue;
    private TextView fadeInValue;
    private Switch btLyricsSwitch;
    private Switch clockSwitch;
    private Spinner clockModeSpinner;
    private Switch autoSave;
    private Switch wifiOnly;
    private Switch sleepSwitch;
    private SeekBar sleepSeek;
    private TextView sleepValueText;
    private Spinner eqSpinner;
    private Spinner qualitySpinner;
    private boolean qualityReady = false;
    private TextView statusText;
    private TextView versionText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        SystemBars.apply(this);

        apiInput = findViewById(R.id.apiInput);
        tokenInput = findViewById(R.id.tokenInput);
        gaplessSpinner = findViewById(R.id.gaplessSpinner);
        fadeOutSeek = findViewById(R.id.fadeOutSeek);
        fadeInSeek = findViewById(R.id.fadeInSeek);
        fadeOutValue = findViewById(R.id.fadeOutValue);
        fadeInValue = findViewById(R.id.fadeInValue);
        btLyricsSwitch = findViewById(R.id.btLyricsSwitch);
        clockSwitch = findViewById(R.id.clockSwitch);
        clockModeSpinner = findViewById(R.id.clockModeSpinner);
        autoSave = findViewById(R.id.autoSaveSwitch);
        wifiOnly = findViewById(R.id.wifiSwitch);
        sleepSwitch = findViewById(R.id.sleepSwitch);
        sleepSeek = findViewById(R.id.sleepSeek);
        sleepValueText = findViewById(R.id.sleepValueText);
        eqSpinner = findViewById(R.id.eqSpinner);
        qualitySpinner = findViewById(R.id.qualitySpinner);
        statusText = findViewById(R.id.statusText);
        versionText = findViewById(R.id.versionText);
        versionText.setText(appVersion());

        apiInput.setText(Prefs.baseUrl(this));
        tokenInput.setText(Prefs.token(this));
        gaplessSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, Prefs.GAPLESS_LABELS));
        gaplessSpinner.setSelection(Prefs.gaplessMode(this));
        gaplessSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, android.view.View view, int pos, long id) {
                if (gaplessReady) {
                    Prefs.gaplessMode(SettingsActivity.this, pos);
                    startService(new Intent(SettingsActivity.this, PlaybackService.class).setAction("gapless_changed"));
                    statusText.setText("设置已自动保存");
                }
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
        });
        gaplessReady = true;

        fadeOutSeek.setProgress(Prefs.fadeOutSec(this));
        fadeInSeek.setProgress(Prefs.fadeInSec(this));
        updateFadeLabels();
        SeekBar.OnSeekBarChangeListener fadeWatcher = new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                if (seekBar == fadeOutSeek) Prefs.fadeOutSec(SettingsActivity.this, progress);
                else Prefs.fadeInSec(SettingsActivity.this, progress);
                updateFadeLabels();
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                startService(new Intent(SettingsActivity.this, PlaybackService.class).setAction("gapless_changed"));
                statusText.setText("设置已自动保存");
            }
        };
        fadeOutSeek.setOnSeekBarChangeListener(fadeWatcher);
        fadeInSeek.setOnSeekBarChangeListener(fadeWatcher);
        btLyricsSwitch.setChecked(Prefs.btLyrics(this));
        clockSwitch.setChecked(Prefs.showClock(this));
        clockModeSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, new String[]{"24 小时制", "12 小时制"}));
        clockModeSpinner.setSelection(Prefs.clock24(this) ? 0 : 1);
        clockModeSpinner.setEnabled(clockSwitch.isChecked());
        clockModeSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, android.view.View view, int pos, long id) {
                Prefs.clock24(SettingsActivity.this, pos == 0);
                statusText.setText("设置已自动保存");
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
        });
        clockSwitch.setOnCheckedChangeListener((btn, checked) -> {
            Prefs.showClock(SettingsActivity.this, checked);
            clockModeSpinner.setEnabled(checked);
            statusText.setText("设置已自动保存");
        });
        autoSave.setChecked(Prefs.autoSave(this));
        wifiOnly.setChecked(Prefs.wifiOnly(this));
        sleepSwitch.setChecked(Prefs.sleepEnabled(this));
        sleepSeek.setProgress(Prefs.sleepMinutes(this) - 1);
        updateSleepLabel();

        sleepSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                Prefs.sleepMinutes(SettingsActivity.this, progress + 1);
                if (sleepSwitch.isChecked()) {
                    Prefs.sleepDeadline(SettingsActivity.this,
                            System.currentTimeMillis() + (progress + 1) * 60_000L);
                    startService(new Intent(SettingsActivity.this, PlaybackService.class).setAction("sleep_changed"));
                }
                updateSleepLabel();
                statusText.setText("设置已自动保存");
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        sleepSwitch.setOnCheckedChangeListener((btn, checked) -> {
            Prefs.sleepEnabled(SettingsActivity.this, checked);
            long deadline = checked ? System.currentTimeMillis() + Prefs.sleepMinutes(SettingsActivity.this) * 60_000L : 0L;
            Prefs.sleepDeadline(SettingsActivity.this, deadline);
            startService(new Intent(SettingsActivity.this, PlaybackService.class).setAction("sleep_changed"));
            updateSleepLabel();
            statusText.setText("设置已自动保存");
        });

        qualitySpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, Prefs.QUALITY_LABELS));
        qualitySpinner.setSelection(Prefs.qualityIndex(this));
        qualitySpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, android.view.View view, int pos, long id) {
                if (qualityReady) applyQuality(pos);
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
        });
        qualityReady = true;

        ArrayAdapter<String> eqAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, EqPresets.NAMES);
        eqSpinner.setAdapter(eqAdapter);
        String currentEq = Prefs.eqPreset(this);
        for (int i = 0; i < EqPresets.NAMES.length; i++) {
            if (EqPresets.NAMES[i].equals(currentEq)) { eqSpinner.setSelection(i); break; }
        }
        eqSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, android.view.View view, int pos, long id) {
                Prefs.eqPreset(SettingsActivity.this, EqPresets.NAMES[pos]);
                startService(new Intent(SettingsActivity.this, PlaybackService.class).setAction("eq_changed"));
                statusText.setText("设置已自动保存");
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
        });

        android.text.TextWatcher textWatcher = new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                Prefs.baseUrl(SettingsActivity.this, apiInput.getText().toString());
                Prefs.token(SettingsActivity.this, tokenInput.getText().toString());
                statusText.setText("设置已自动保存");
            }
        };
        apiInput.addTextChangedListener(textWatcher);
        tokenInput.addTextChangedListener(textWatcher);

        android.widget.CompoundButton.OnCheckedChangeListener toggleWatcher = (btn, checked) -> {
            Prefs.autoSave(SettingsActivity.this, autoSave.isChecked());
            Prefs.wifiOnly(SettingsActivity.this, wifiOnly.isChecked());
            statusText.setText("设置已自动保存");
        };
        autoSave.setOnCheckedChangeListener(toggleWatcher);
        wifiOnly.setOnCheckedChangeListener(toggleWatcher);
        btLyricsSwitch.setOnCheckedChangeListener((btn, checked) -> {
            Prefs.btLyrics(SettingsActivity.this, checked);
            startService(new Intent(SettingsActivity.this, PlaybackService.class).setAction("bt_lyrics_changed"));
            statusText.setText("设置已自动保存");
        });

        findViewById(R.id.testBtn).setOnClickListener(v -> {
            save();
            statusText.setText("正在连接...");
            Executors.newSingleThreadExecutor().execute(() -> {
                try {
                    JSONObject o = Api.getJson(this, "car/status", null);
                    String msg = "已连通 · 上游端口 " + o.optInt("upstream_port")
                            + " · 音质 " + o.optString("quality", Prefs.quality(this))
                            + " · " + (o.optBoolean("logged_in") ? "已登录" : "未登录（需扫码）");
                    runOnUiThread(() -> statusText.setText(msg));
                } catch (Exception e) {
                    runOnUiThread(() -> statusText.setText("连接失败: " + e.getMessage()));
                }
            });
        });

        findViewById(R.id.categoryBtn).setOnClickListener(v -> {
            save();
            startActivity(new Intent(this, CategoryActivity.class));
        });
    }

    /** 同步切换 PC Agent 与手机端的音质档位，成功后按新目录重新索引本地歌曲。 */
    private void applyQuality(int pos) {
        if (pos < 0 || pos >= Prefs.QUALITY_LEVELS.length) return;
        final String level = Prefs.QUALITY_LEVELS[pos];
        if (level.equals(Prefs.quality(this))) return;
        save();
        statusText.setText("正在切换音质...");
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                JSONObject o = Api.getJson(SettingsActivity.this, "car/quality",
                        java.util.Collections.singletonMap("level", level));
                runOnUiThread(() -> {
                    if (o.optInt("code") == 200) {
                        Prefs.quality(SettingsActivity.this, level);
                        startService(new Intent(SettingsActivity.this, PlaybackService.class)
                                .setAction("quality_changed"));
                        statusText.setText("已切换为 "
                                + o.optString("label", Prefs.QUALITY_LABELS[pos])
                                + "，PC 与手机按此音质分目录缓存");
                    } else {
                        qualitySpinner.setSelection(Prefs.qualityIndex(SettingsActivity.this), true);
                        statusText.setText("切换失败: " + o.optString("msg", "未知错误"));
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    qualitySpinner.setSelection(Prefs.qualityIndex(SettingsActivity.this), true);
                    statusText.setText("切换失败: " + e.getMessage());
                });
            }
        });
    }

    @SuppressWarnings("deprecation")
    private String appVersion() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            return "NaviMusic " + info.versionName + "（versionCode " + code + "）";
        } catch (Exception e) {
            return "NaviMusic";
        }
    }

    private void updateFadeLabels() {
        fadeOutValue.setText("当前歌曲尾部淡出：" + fadeOutSeek.getProgress() + " 秒");
        fadeInValue.setText("下一首开头淡进：" + fadeInSeek.getProgress() + " 秒");
    }

    private void updateSleepLabel() {
        int minutes = Prefs.sleepMinutes(this);
        if (!sleepSwitch.isChecked()) {
            sleepValueText.setText(minutes + " 分钟后停止（未开启）");
            return;
        }
        long left = Prefs.sleepDeadline(this) - System.currentTimeMillis();
        if (left > 0) {
            int leftMin = (int) ((left + 59_999L) / 60_000L);
            sleepValueText.setText("已开启 · 约 " + leftMin + " 分钟后停止（设定 " + minutes + " 分钟）");
        } else {
            sleepValueText.setText("已开启 · " + minutes + " 分钟后停止");
        }
    }

    private void save() {
        Prefs.baseUrl(this, apiInput.getText().toString());
        Prefs.token(this, tokenInput.getText().toString());
        Prefs.autoSave(this, autoSave.isChecked());
        Prefs.wifiOnly(this, wifiOnly.isChecked());
        Prefs.gaplessMode(this, gaplessSpinner.getSelectedItemPosition());
        Prefs.fadeOutSec(this, fadeOutSeek.getProgress());
        Prefs.fadeInSec(this, fadeInSeek.getProgress());
        Prefs.btLyrics(this, btLyricsSwitch.isChecked());
        Prefs.showClock(this, clockSwitch.isChecked());
        Prefs.clock24(this, clockModeSpinner.getSelectedItemPosition() == 0);
        Prefs.eqPreset(this, EqPresets.NAMES[eqSpinner.getSelectedItemPosition()]);
    }
}
