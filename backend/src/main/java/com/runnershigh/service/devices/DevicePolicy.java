package com.runnershigh.service.devices;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
@Component
public record DevicePolicy(Duration enrollmentTtl,Duration connectionLease,Duration receiptTtl,int maxActivePerAccount,int maxRecords,int maxConnections,int maxReceipts,int maxJsonBytes,String cookieName,boolean cookieSecure){
    public DevicePolicy(@Value("${rhv.devices.enrollment-ttl}")Duration enrollmentTtl,@Value("${rhv.devices.connection-lease}")Duration connectionLease,@Value("${rhv.devices.receipt-ttl}")Duration receiptTtl,@Value("${rhv.devices.max-active-per-account}")int maxActivePerAccount,@Value("${rhv.devices.max-records}")int maxRecords,@Value("${rhv.devices.max-connections}")int maxConnections,@Value("${rhv.devices.max-receipts}")int maxReceipts,@Value("${rhv.devices.max-json-bytes}")int maxJsonBytes,@Value("${rhv.devices.cookie-name}")String cookieName,@Value("${rhv.devices.cookie-secure}")boolean cookieSecure){
        for(Duration d:new Duration[]{
            enrollmentTtl,connectionLease,receiptTtl
        }
        )if(d==null||d.compareTo(Duration.ofSeconds(1))<0||d.compareTo(Duration.ofDays(365))>0)throw new IllegalArgumentException("invalid_device_policy");
        if(maxActivePerAccount<1||maxActivePerAccount>100000||maxRecords<1||maxRecords>10000000||maxConnections<1||maxConnections>10000000||maxReceipts<1||maxReceipts>10000000||maxJsonBytes<1||maxJsonBytes>8192||!(cookieName.equals("__Host-RHV_DEVICE")&&cookieSecure||cookieName.equals("RHV_DEVICE_LOCAL")&&!cookieSecure))throw new IllegalArgumentException("invalid_device_policy");
        this.enrollmentTtl=enrollmentTtl;
        this.connectionLease=connectionLease;
        this.receiptTtl=receiptTtl;
        this.maxActivePerAccount=maxActivePerAccount;
        this.maxRecords=maxRecords;
        this.maxConnections=maxConnections;
        this.maxReceipts=maxReceipts;
        this.maxJsonBytes=maxJsonBytes;
        this.cookieName=cookieName;
        this.cookieSecure=cookieSecure;
    }
}
