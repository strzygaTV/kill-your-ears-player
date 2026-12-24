package tv.strzyga.killyourears;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Po restarcie telefonu albo aktualizacji aplikacji budzik ustawia się na nowo. */
public class Boot extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) { KyeService.scheduleAlarm(c); }
}
