package top.weixiansen574.hybridfilexfer.clipsync;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.MenuItem;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import top.weixiansen574.hybridfilexfer.R;

/**
 * 独立输入页：手机上打字或手动选图（支持多选）→ 一键推送到电脑剪贴板。
 *
 * 为什么单独开页面：放在主界面时，键盘弹起会把窗口压扁，输入框内容没填满就滚不动，
 * 光标跑到可视区外，看不到正在打的字。这里输入框用 weight 占满剩余高度、
 * 键盘弹起时窗口整体收缩（adjustResize），光标始终可见。
 *
 * 同时提供手动选图发送能力：安卓输入法大多不提供截图/图片剪贴板，
 * 可直接从系统照片选择器单选或多选截图/照片推到电脑剪贴板。
 *
 * 发送逻辑与「自动同步」开关无关：没开同步会自动拉起再发；
 * 没有设备在线时内容存进「历史」，可稍后在历史页手动补发，或点预览条「重发」。
 */
public class SendTextActivity extends AppCompatActivity {

    /**
     * 多选连续发图时每张之间的发送间隔（毫秒）。
     * PC 端剪贴板工作线程每 500ms 消费一次写入队列，留出略大于一个轮询周期的间隔，
     * 可让 Windows 系统剪贴板与 Win+V 剪贴板历史逐张完整记录，避免同一轮瞬间覆盖。
     */
    private static final long MULTI_IMAGE_SEND_INTERVAL_MS = 650L;

    private EditText etSendText;
    private CheckBox cbSendToClipboard;
    private TextView tvSendCount;
    private TextView tvSendStatus;
    private Button btnSendImage;
    private View layoutImagePreview;
    private ImageView ivImagePreview;
    private TextView tvImageInfo;
    private TextView tvImageStatus;
    private Button btnResendImage;
    private Button btnClearPreview;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService imageExecutor = Executors.newSingleThreadExecutor();
    private List<ClipboardReader.EncodedImage> lastEncodedImages = Collections.emptyList();
    private boolean processingImage = false;

    private final ActivityResultLauncher<PickVisualMediaRequest> pickMultipleVisualMediaLauncher =
            registerForActivityResult(new ActivityResultContracts.PickMultipleVisualMedia(), uris -> {
                if (uris != null && !uris.isEmpty()) {
                    handleSelectedImages(uris);
                }
            });

    private final ActivityResultLauncher<Intent> fallbackPickImagesLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                    List<Uri> uris = extractSelectedUris(result.getData());
                    if (!uris.isEmpty()) {
                        handleSelectedImages(uris);
                    }
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_send_text);

        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle(R.string.clip_send_title);
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }

        etSendText = findViewById(R.id.et_send_text);
        cbSendToClipboard = findViewById(R.id.cb_send_to_clipboard);
        tvSendCount = findViewById(R.id.tv_send_count);
        tvSendStatus = findViewById(R.id.tv_send_status);
        btnSendImage = findViewById(R.id.btn_send_image);
        layoutImagePreview = findViewById(R.id.layout_image_preview);
        ivImagePreview = findViewById(R.id.iv_image_preview);
        tvImageInfo = findViewById(R.id.tv_image_info);
        tvImageStatus = findViewById(R.id.tv_image_status);
        btnResendImage = findViewById(R.id.btn_resend_image);
        btnClearPreview = findViewById(R.id.btn_clear_preview);
        Button btnSend = findViewById(R.id.btn_send_text);

        etSendText.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                updateSendCount();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        updateSendCount();

        btnSend.setOnClickListener(v -> send());
        btnSendImage.setOnClickListener(v -> openImagePicker());
        btnResendImage.setOnClickListener(v -> {
            if (!lastEncodedImages.isEmpty() && !processingImage) {
                setImageBusy(true);
                sendImageBatch(lastEncodedImages);
            }
        });
        btnClearPreview.setOnClickListener(v -> {
            if (!processingImage) {
                clearImagePreview();
            }
        });

        // 进来就聚焦并弹出键盘，少一步点击
        etSendText.requestFocus();
        etSendText.post(() -> {
            InputMethodManager imm =
                    (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(etSendText, InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        uiHandler.post(statusUpdater);
    }

    @Override
    protected void onPause() {
        super.onPause();
        uiHandler.removeCallbacks(statusUpdater);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        uiHandler.removeCallbacksAndMessages(null);
        imageExecutor.shutdownNow();
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    /** 输入时实时显示已用字节数（协议单条上限 65535 字节，超出会变红） */
    private void updateSendCount() {
        if (etSendText == null || tvSendCount == null) {
            return;
        }
        int bytes = ClipSyncService.utf8Length(etSendText.getText().toString());
        int max = ClipSyncService.MAX_TEXT_BYTES;
        tvSendCount.setText(bytes + " / " + max + " 字节");
        tvSendCount.setTextColor(ContextCompat.getColor(this,
                bytes > max ? android.R.color.holo_red_dark : R.color.blue_background_dark));
    }

    /** 顶部状态行：有没有设备在线，每秒刷新 */
    private final Runnable statusUpdater = new Runnable() {
        @Override
        public void run() {
            if (tvSendStatus != null) {
                int n = ClipSyncService.getOnlineDeviceCount();
                tvSendStatus.setText(n > 0
                        ? getString(R.string.clip_send_status_online, n)
                        : getString(R.string.clip_send_status_offline));
            }
            uiHandler.postDelayed(this, 1000);
        }
    };

    /** 打开系统图片选择器（支持多选；优先 Photo Picker，不兼容时降级 ACTION_GET_CONTENT） */
    private void openImagePicker() {
        if (processingImage) {
            return;
        }
        try {
            pickMultipleVisualMediaLauncher.launch(new PickVisualMediaRequest.Builder()
                    .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly.INSTANCE)
                    .build());
        } catch (ActivityNotFoundException | SecurityException e) {
            try {
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.setType("image/*");
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                fallbackPickImagesLauncher.launch(intent);
            } catch (ActivityNotFoundException ignored) {
                Toast.makeText(this, R.string.clip_send_image_read_failed, Toast.LENGTH_SHORT).show();
            }
        }
    }

    private static List<Uri> extractSelectedUris(Intent data) {
        List<Uri> uris = new ArrayList<>();
        ClipData clipData = data.getClipData();
        if (clipData != null) {
            for (int i = 0; i < clipData.getItemCount(); i++) {
                Uri uri = clipData.getItemAt(i).getUri();
                if (uri != null) {
                    uris.add(uri);
                }
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        return uris;
    }

    /** 后台串行解码与编码所选图片（避免多张同时解码 OOM），全部完成后按序推送 */
    private void handleSelectedImages(List<Uri> uris) {
        setImageBusy(true);
        final Context appCtx = getApplicationContext();
        final List<Uri> targets = new ArrayList<>(uris);
        imageExecutor.execute(() -> {
            List<ClipboardReader.EncodedImage> encodedList = new ArrayList<>(targets.size());
            int failedCount = 0;
            Bitmap thumb = null;
            for (Uri uri : targets) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                ClipboardReader.EncodedImage encoded = ClipboardReader.encodeImageFromUri(appCtx, uri);
                if (encoded != null && encoded.data != null && encoded.data.length > 0) {
                    encodedList.add(encoded);
                    if (thumb == null) {
                        thumb = HistoryActivity.decodeSampled(encoded.data, 160);
                    }
                } else {
                    failedCount++;
                }
            }
            final Bitmap finalThumb = thumb;
            final int finalFailedCount = failedCount;
            uiHandler.post(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (encodedList.isEmpty()) {
                    setImageBusy(false);
                    Toast.makeText(this, R.string.clip_send_image_read_failed, Toast.LENGTH_LONG).show();
                    return;
                }
                if (finalFailedCount > 0) {
                    Toast.makeText(this,
                            getString(R.string.clip_send_images_partial_read_failed, finalFailedCount),
                            Toast.LENGTH_SHORT).show();
                }
                showImagesPreview(encodedList, finalThumb);
                sendImageBatch(encodedList);
            });
        });
    }

    private void setImageBusy(boolean busy) {
        processingImage = busy;
        if (btnSendImage != null) {
            btnSendImage.setEnabled(!busy);
            btnSendImage.setText(busy ? R.string.clip_send_image_processing : R.string.clip_send_image);
        }
        if (btnResendImage != null) {
            btnResendImage.setEnabled(!busy);
        }
        if (btnClearPreview != null) {
            btnClearPreview.setEnabled(!busy);
        }
    }

    private void showImagesPreview(List<ClipboardReader.EncodedImage> encodedList, Bitmap thumb) {
        lastEncodedImages = new ArrayList<>(encodedList);
        if (layoutImagePreview == null) {
            return;
        }
        layoutImagePreview.setVisibility(View.VISIBLE);
        if (ivImagePreview != null) {
            ivImagePreview.setImageBitmap(thumb);
        }
        if (tvImageInfo != null) {
            if (encodedList.size() == 1) {
                ClipboardReader.EncodedImage single = encodedList.get(0);
                int kb = Math.max(1, single.data.length / 1024);
                tvImageInfo.setText(getString(R.string.clip_send_image_preview_info,
                        single.width, single.height, kb));
            } else {
                long totalBytes = 0;
                for (ClipboardReader.EncodedImage item : encodedList) {
                    totalBytes += item.data.length;
                }
                int totalKb = Math.max(1, (int) (totalBytes / 1024));
                tvImageInfo.setText(getString(R.string.clip_send_images_preview_info,
                        encodedList.size(), totalKb));
            }
        }
        if (tvImageStatus != null) {
            tvImageStatus.setText(encodedList.size() == 1
                    ? getString(R.string.clip_send_image_sending)
                    : getString(R.string.clip_send_images_sending, 1, encodedList.size()));
        }
    }

    private void clearImagePreview() {
        lastEncodedImages = Collections.emptyList();
        if (ivImagePreview != null) {
            ivImagePreview.setImageDrawable(null);
        }
        if (layoutImagePreview != null) {
            layoutImagePreview.setVisibility(View.GONE);
        }
    }

    /** 未开同步就先拉起服务（异步就绪），就绪后延迟一会儿再投递 */
    private void send() {
        String text = etSendText.getText().toString();
        if (text.trim().isEmpty()) {
            Toast.makeText(this, R.string.clip_send_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        final boolean toLocal = cbSendToClipboard.isChecked();
        if (ClipSyncService.ensureStarted(this, this)) {
            doSend(text, toLocal);
        } else {
            Toast.makeText(this, R.string.clip_send_starting, Toast.LENGTH_SHORT).show();
            uiHandler.postDelayed(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    doSend(text, toLocal);
                }
            }, 900);
        }
    }

    private void doSend(String text, boolean toLocal) {
        boolean queued = ClipSyncService.sendUserText(text, toLocal, sent -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (sent > 0) {
                Toast.makeText(this, getString(R.string.clip_send_ok, sent), Toast.LENGTH_SHORT).show();
                etSendText.setText("");
            } else if (sent == ClipSyncService.RESULT_TOO_LONG) {
                Toast.makeText(this, getString(R.string.clip_send_too_long,
                        ClipSyncService.utf8Length(text), ClipSyncService.MAX_TEXT_BYTES),
                        Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, R.string.clip_send_no_device, Toast.LENGTH_LONG).show();
            }
        });
        if (!queued) {
            Toast.makeText(this, R.string.clip_send_no_service, Toast.LENGTH_LONG).show();
        }
    }

    /** 未开同步就先拉起服务，随后按序投递选中的图片列表 */
    private void sendImageBatch(List<ClipboardReader.EncodedImage> encodedList) {
        if (tvImageStatus != null) {
            tvImageStatus.setText(encodedList.size() == 1
                    ? getString(R.string.clip_send_image_sending)
                    : getString(R.string.clip_send_images_sending, 1, encodedList.size()));
        }
        final boolean toLocal = cbSendToClipboard.isChecked();
        if (ClipSyncService.ensureStarted(this, this)) {
            sendNextImage(encodedList, 0, 0, 0, toLocal);
        } else {
            Toast.makeText(this, R.string.clip_send_starting, Toast.LENGTH_SHORT).show();
            uiHandler.postDelayed(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    sendNextImage(encodedList, 0, 0, 0, toLocal);
                }
            }, 900);
        }
    }

    private void sendNextImage(List<ClipboardReader.EncodedImage> list, int index,
                               int successCount, int maxSentDevices, boolean toLocal) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (index >= list.size()) {
            finishImageBatch(list, successCount, maxSentDevices);
            return;
        }
        if (list.size() > 1 && tvImageStatus != null) {
            tvImageStatus.setText(getString(R.string.clip_send_images_sending, index + 1, list.size()));
        }

        ClipboardReader.EncodedImage encoded = list.get(index);
        // 多张图时只把最后一张写进手机剪贴板，减少不必要的临时文件 I/O
        boolean writeLocal = toLocal && (index == list.size() - 1);
        boolean queued = ClipSyncService.sendUserImage(encoded.data, encoded.mime, writeLocal, sent -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (sent == ClipSyncService.RESULT_TOO_LONG && list.size() == 1) {
                setImageBusy(false);
                if (tvImageStatus != null) {
                    tvImageStatus.setText(R.string.clip_send_image_status_failed);
                }
                Toast.makeText(this, R.string.clip_send_too_large_image, Toast.LENGTH_LONG).show();
                return;
            }
            int nextSuccess = sent > 0 ? successCount + 1 : successCount;
            int nextMaxDevices = Math.max(maxSentDevices, Math.max(0, sent));
            if (index + 1 < list.size()) {
                if (sent > 0) {
                    uiHandler.postDelayed(() ->
                            sendNextImage(list, index + 1, nextSuccess, nextMaxDevices, toLocal),
                            MULTI_IMAGE_SEND_INTERVAL_MS);
                } else {
                    // 无设备在线时直接把剩余图片快速记入历史，不再额外等待
                    sendNextImage(list, index + 1, nextSuccess, nextMaxDevices, toLocal);
                }
            } else {
                finishImageBatch(list, nextSuccess, nextMaxDevices);
            }
        });
        if (!queued) {
            setImageBusy(false);
            if (tvImageStatus != null) {
                tvImageStatus.setText(R.string.clip_send_image_status_failed);
            }
            Toast.makeText(this, R.string.clip_send_no_service, Toast.LENGTH_LONG).show();
        }
    }

    private void finishImageBatch(List<ClipboardReader.EncodedImage> list,
                                  int successCount, int maxSentDevices) {
        setImageBusy(false);
        if (list.size() == 1) {
            int kb = Math.max(1, list.get(0).data.length / 1024);
            if (successCount > 0) {
                if (tvImageStatus != null) {
                    tvImageStatus.setText(getString(R.string.clip_send_image_status_ok, maxSentDevices));
                }
                Toast.makeText(this,
                        getString(R.string.clip_send_image_ok, kb, maxSentDevices),
                        Toast.LENGTH_SHORT).show();
            } else {
                if (tvImageStatus != null) {
                    tvImageStatus.setText(R.string.clip_send_image_status_offline);
                }
                Toast.makeText(this, R.string.clip_send_image_no_device, Toast.LENGTH_LONG).show();
            }
        } else {
            if (successCount > 0) {
                if (tvImageStatus != null) {
                    tvImageStatus.setText(getString(R.string.clip_send_images_status_ok,
                            successCount, maxSentDevices));
                }
                Toast.makeText(this,
                        getString(R.string.clip_send_images_ok, successCount, maxSentDevices),
                        Toast.LENGTH_LONG).show();
            } else {
                if (tvImageStatus != null) {
                    tvImageStatus.setText(R.string.clip_send_image_status_offline);
                }
                Toast.makeText(this,
                        getString(R.string.clip_send_images_no_device, list.size()),
                        Toast.LENGTH_LONG).show();
            }
        }
    }
}
