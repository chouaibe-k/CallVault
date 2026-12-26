package com.chouaibe.callvault.shizuku;

import android.os.ParcelFileDescriptor;

interface IShizukuCallAudioService {
    int getUid();
    String startVoiceCallCapture(in ParcelFileDescriptor writePipe, int preferredSampleRateHz);
    void stopCapture();
    void destroy();
}
