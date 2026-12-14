package com.runnershigh.service.devices;
public final class DeviceFailure extends RuntimeException {
    private final int status;
    public DeviceFailure(int status,String code){
        super(code);
        this.status=status;
    }
    public int status(){
        return status;
    }
}
