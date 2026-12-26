package io.github.cheldanya.testcast.runtime;

import android.content.Context;
import android.os.Build;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Opt-in PID-filtered logcat capture with automatic file rotation. */
public final class DiagnosticFileLogger {
    private static final String TAG="TestCast/Diagnostics";
    private static final String LOG_NAME="testcast-full.log";
    private static final long MAX_BYTES=8L*1024L*1024L;
    private static final int BACKUPS=3;
    private static volatile DiagnosticFileLogger instance;
    private final Context context;
    private final Object lock=new Object();
    private volatile boolean enabled;
    private volatile java.lang.Process process;
    private volatile Thread thread;

    private DiagnosticFileLogger(Context context){this.context=context.getApplicationContext();}
    public static DiagnosticFileLogger getInstance(Context context){
        if(instance==null)synchronized(DiagnosticFileLogger.class){
            if(instance==null)instance=new DiagnosticFileLogger(context);
        }
        return instance;
    }
    /** Restore the user's diagnostic logging preference when the receiver service starts. */
    public void syncWithSettings(){
        setEnabled(new ReceiverSettings(context).isDiagnosticLogEnabled());
    }
    public void setEnabled(boolean value){
        synchronized(lock){
            if(value){
                enabled=true;
                startLocked();
            }else{
                stopLocked();
            }
        }
    }
    public boolean isEnabled(){return enabled;}
    public File getLogFile(){
        File dir=new File(context.getFilesDir(),"diagnostics");
        if(!dir.exists()&&!dir.mkdirs())Log.e(TAG,"Cannot create "+dir);
        return new File(dir,LOG_NAME);
    }
    public String getLogPathLabel(){return "Файл: files/diagnostics/"+LOG_NAME+" · ротация 8 МБ × "+BACKUPS;}
    public void stopCapture(){synchronized(lock){stopLocked();}}
    private void startLocked(){
        if(!enabled)return;
        if(thread!=null&&thread.isAlive())return;
        thread=new Thread(this::captureLoop,"TestCast-FileLogger");
        thread.setDaemon(true);thread.start();
    }
    private void stopLocked(){
        enabled=false;
        java.lang.Process active=process;process=null;
        if(active!=null)try{active.destroy();}catch(RuntimeException ignored){}
        Thread running=thread;thread=null;
        if(running!=null&&running!=Thread.currentThread())running.interrupt();
    }
    private void captureLoop(){
        File file=getLogFile();
        writeHeader(file);
        while(enabled&&!Thread.currentThread().isInterrupted()){
            java.lang.Process child=null;
            try{
                String pid=String.valueOf(android.os.Process.myPid());
                ProcessBuilder builder=Build.VERSION.SDK_INT>=Build.VERSION_CODES.N
                        ?new ProcessBuilder("logcat","-b","all","-v","threadtime","--pid="+pid)
                        :new ProcessBuilder("logcat","-b","all","-v","threadtime");
                builder.redirectErrorStream(true);
                child=builder.start();
                synchronized(lock){if(!enabled){child.destroy();break;}process=child;}
                try(BufferedReader reader=new BufferedReader(new InputStreamReader(
                        child.getInputStream(),StandardCharsets.UTF_8))){
                    String line;
                    while(enabled&&!Thread.currentThread().isInterrupted()&&(line=reader.readLine())!=null){
                        if(Build.VERSION.SDK_INT<Build.VERSION_CODES.N&&!belongsToPid(line,pid))continue;
                        append(file,line);
                    }
                }
                int exit=child.waitFor();
                if(enabled)append(file,"[DiagnosticFileLogger] logcat exited "+exit+"; restarting");
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();break;}
            catch(Exception error){append(file,"[DiagnosticFileLogger] capture error: "+error);
                Log.e(TAG,"Logcat capture failed",error);}
            finally{
                synchronized(lock){if(process==child)process=null;}
                if(child!=null)try{child.destroy();}catch(RuntimeException ignored){}
            }
            if(enabled&&!Thread.currentThread().isInterrupted())try{Thread.sleep(1000L);}
            catch(InterruptedException interrupted){Thread.currentThread().interrupt();break;}
        }
        append(file,"[DiagnosticFileLogger] capture stopped");
        synchronized(lock){
            if(thread==Thread.currentThread())thread=null;
            // A rapid off/on toggle can arrive while the old logcat process is exiting.
            if(enabled)startLocked();
        }
    }
    private static boolean belongsToPid(String line,String pid){
        String[] parts=line.trim().split("\\s+",5);
        return parts.length>=3&&pid.equals(parts[2]);
    }
    private void writeHeader(File file){
        append(file,"============================================================");
        append(file,"FULL LOGGING STARTED · "+new java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss.SSS",java.util.Locale.US).format(new java.util.Date()));
        append(file,"package="+context.getPackageName()+" pid="+android.os.Process.myPid()
                +" sdk="+Build.VERSION.SDK_INT+" device="+Build.MANUFACTURER+"/"+Build.MODEL);
        append(file,"Captures TestCast process logcat only. Cookie/token values and media payloads are not added.");
        append(file,"============================================================");
    }
    private synchronized void append(File file,String line){
        try{
            File dir=file.getParentFile();if(dir!=null&&!dir.exists())dir.mkdirs();
            if(file.length()+line.length()+1>MAX_BYTES)rotate(file);
            try(FileOutputStream out=new FileOutputStream(file,true)){
                out.write((line+"\n").getBytes(StandardCharsets.UTF_8));out.flush();
            }
        }catch(Exception error){Log.e(TAG,"Cannot write diagnostics file",error);}
    }
    private static void rotate(File current){
        for(int i=BACKUPS;i>=2;i--){
            File from=new File(current.getParentFile(),LOG_NAME+"."+(i-1));
            File to=new File(current.getParentFile(),LOG_NAME+"."+i);
            if(to.exists())to.delete();if(from.exists())from.renameTo(to);
        }
        File first=new File(current.getParentFile(),LOG_NAME+".1");
        if(first.exists())first.delete();if(current.exists())current.renameTo(first);
    }
}
