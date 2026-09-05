package top.weixiansen574.hybridfilexfer.clipsync;

import top.weixiansen574.hybridfilexfer.R;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 剪贴板历史页面：查看同步服务运行期间复制过的内容。
 * - 点条目：查看全文 / 图片大图，对话框里可「同步到设备」
 * - 点条目右侧「同步」按钮：立即推送到所有已连接设备（不受自动同步开关影响）
 * - 长按条目：删除该条
 * - 右上「清空」：清空全部历史
 */
public class HistoryActivity extends AppCompatActivity {

    private List<ClipHistory.Entry> entries = new ArrayList<>();
    private HistoryAdapter adapter;
    private TextView emptyView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_history);

        ListView list = findViewById(R.id.list_history);
        emptyView = findViewById(R.id.tv_empty);
        adapter = new HistoryAdapter();
        list.setAdapter(adapter);

        list.setOnItemClickListener((parent, view, position, id) -> showDetail(entries.get(position)));
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            confirmDelete(entries.get(position));
            return true;
        });

        Button clearBtn = findViewById(R.id.btn_clear);
        clearBtn.setOnClickListener(v ->
                new AlertDialog.Builder(this)
                        .setTitle("清空剪贴板历史")
                        .setMessage("确定清空全部历史记录？")
                        .setPositiveButton("清空", (d, w) -> {
                            ClipHistory.clear();
                            refresh();
                        })
                        .setNegativeButton("取消", null)
                        .show());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        entries = ClipHistory.snapshot();
        // 最新的排最上面，方便直接取最近复制的内容
        java.util.Collections.reverse(entries);
        adapter.notifyDataSetChanged();
        emptyView.setVisibility(entries.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void showDetail(ClipHistory.Entry e) {
        String time = formatTime(e.time);
        if (e.type == ClipHistory.TYPE_TEXT) {
            new AlertDialog.Builder(this)
                    .setTitle(time + " · " + e.sizeText())
                    .setMessage(e.text)
                    .setPositiveButton("同步到设备", (d, w) -> sync(e))
                    .setNegativeButton("关闭", null)
                    .show();
        } else {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(decodeSampled(e.image, 1280));
            iv.setAdjustViewBounds(true);
            new AlertDialog.Builder(this)
                    .setTitle(time + " · " + e.sizeText())
                    .setView(iv)
                    .setPositiveButton("同步到设备", (d, w) -> sync(e))
                    .setNegativeButton("关闭", null)
                    .show();
        }
    }

    private void confirmDelete(ClipHistory.Entry e) {
        new AlertDialog.Builder(this)
                .setTitle("删除这条记录？")
                .setMessage(e.type == ClipHistory.TYPE_TEXT ? e.preview() : "[图片]")
                .setPositiveButton("删除", (d, w) -> {
                    ClipHistory.remove(e);
                    refresh();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 手动推送一条历史到所有已连接设备 */
    private void sync(ClipHistory.Entry e) {
        boolean queued = ClipSyncService.pushToDevices(e);
        String msg = queued ? "已发送到所有设备"
                : "发送失败：请先开启剪贴板同步，并确认有设备在线";
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private static String formatTime(long millis) {
        return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(new Date(millis));
    }

    /** 采样解码图片（缩略图/大图共用，避免大图占满内存） */
    static Bitmap decodeSampled(byte[] data, int maxDim) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            int sample = 1;
            while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
        } catch (Throwable t) {
            return null;
        }
    }

    private class HistoryAdapter extends BaseAdapter {

        @Override
        public int getCount() {
            return entries.size();
        }

        @Override
        public Object getItem(int position) {
            return entries.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView != null ? convertView
                    : LayoutInflater.from(HistoryActivity.this)
                            .inflate(R.layout.item_history, parent, false);
            ClipHistory.Entry e = entries.get(position);

            ImageView icon = row.findViewById(R.id.iv_icon);
            TextView preview = row.findViewById(R.id.tv_preview);
            TextView meta = row.findViewById(R.id.tv_meta);
            Button syncBtn = row.findViewById(R.id.btn_sync);

            if (e.type == ClipHistory.TYPE_IMAGE) {
                icon.setImageBitmap(decodeSampled(e.image, 96));
            } else {
                icon.setImageResource(android.R.drawable.ic_menu_edit);
            }
            preview.setText(e.preview());
            meta.setText(formatTime(e.time) + " · " + e.sizeText());
            syncBtn.setOnClickListener(v -> sync(e));
            return row;
        }
    }
}
