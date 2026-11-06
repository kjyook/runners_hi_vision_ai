package com.runnershigh.service.devices;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.Map;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
class DeviceInputTest {
    private static DevicePolicy policy(String name, boolean secure) {
        return new DevicePolicy(Duration.ofDays(7), Duration.ofMinutes(10), Duration.ofDays(1),
        20, 100000, 10000, 10000, 8192, name, secure);
    }
    private final DevicePolicy local = policy("RHV_DEVICE_LOCAL", false);
    private final DeviceInput input = new DeviceInput(local);
    private MockHttpServletRequest request(byte[] bytes) {
        var request = new MockHttpServletRequest();
        request.setContentType("application/json");
        request.setContent(bytes);
        return request;
    }
    @Test void invalidUtf8ChunkedOversizeAndTrailingObjectsFailClosed() {
        for (byte[] bytes : new byte[][] {
            new byte[] {
                '{','"','x','"',':','"',(byte)0xc3,0x28,'"','}'
            }
            ,
            " ".repeat(8193).getBytes(StandardCharsets.UTF_8), "{} {}".getBytes(StandardCharsets.UTF_8)
        }
        ) {
            var request = request(bytes);
            request.addHeader("Transfer-Encoding", "chunked");
            assertThatThrownBy(() -> input.body(request, "x")).isInstanceOf(DeviceFailure.class).hasMessage("invalid_input");
        }
    }
    @Test void duplicateAndUnknownQueriesAndUnsafeRevisionsFailClosed() {
        var request = new MockHttpServletRequest();
        request.addParameter("facilityId", "a", "b");
        request.addParameter("studentId", "a");
        assertThatThrownBy(() -> DeviceInput.query(request,"facilityId","studentId")).isInstanceOf(DeviceFailure.class);
        for (Object value : new Object[] {
            0, -1, 9007199254740992L, 1.5, Double.NaN, Double.POSITIVE_INFINITY, "1", true
        }
        )
        assertThatThrownBy(() -> DeviceInput.revision(Map.of("revision",value),"revision")).isInstanceOf(DeviceFailure.class);
    }
    @Test void duplicateProofCookiesAreRejectedWithoutServiceInvocation() {
        var service = mock(DeviceService.class);
        var controller = new DeviceController(service,input,local,Clock.systemUTC());
        var request = request("{\"facilityId\":\"a\",\"studentId\":\"b\",\"requestId\":\"c\"}".getBytes(StandardCharsets.UTF_8));
        request.setCookies(new Cookie("RHV_DEVICE_LOCAL","fixture-a"),new Cookie("RHV_DEVICE_LOCAL","fixture-b"));
        assertThatThrownBy(() -> controller.register(null,request)).isInstanceOf(DeviceFailure.class).hasMessage("proof_required");
        verifyNoInteractions(service);
    }
    @Test void productionCookieAttributesAndSecretRedactionAreExplicit() {
        var production = policy("__Host-RHV_DEVICE",true);
        var service = mock(DeviceService.class);
        Instant now=Instant.parse("2026-11-03T00:00:00Z");
        var result=new DeviceService.RegistrationResult(201,Map.of("schemaVersion",1),"fixture-only",now.plusSeconds(60));
        when(service.register(any(),any(),any(),anyString(),anyString(),anyString())).thenReturn(result);
        var controller=new DeviceController(service,new DeviceInput(production),production,Clock.fixed(now,ZoneOffset.UTC));
        var request=request("{\"facilityId\":\"a\",\"studentId\":\"b\",\"requestId\":\"c\"}".getBytes(StandardCharsets.UTF_8));
        var response=controller.register(null,request);
        String header=response.getHeaders().getFirst("Set-Cookie");
        assertThat(header!=null&&header.startsWith("__Host-RHV_DEVICE=")&&header.contains("Secure")&&header.contains("HttpOnly")&&header.contains("SameSite=Lax")&&header.contains("Path=/")&&!header.contains("Domain=")).isTrue();
        assertThat(result.toString().contains("fixture-only")).isFalse();
        assertThatThrownBy(()->policy("__Host-RHV_DEVICE",false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->policy("RHV_DEVICE_LOCAL",true)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void rawJsonRevisionNumbersMatchTheSharedSafeIntegerContract() {
        for(String literal:new String[]{"1","1.0","1e0"}) {
            var parsed=input.body(request(("{\"revision\":"+literal+"}").getBytes(StandardCharsets.UTF_8)),"revision");
            assertThat(DeviceInput.revision(parsed,"revision")).isEqualTo(1L);
        }
        for(String literal:new String[]{"9007199254740991","9.007199254740991e15"}) {
            var parsed=input.body(request(("{\"revision\":"+literal+"}").getBytes(StandardCharsets.UTF_8)),"revision");
            assertThat(DeviceInput.revision(parsed,"revision")).isEqualTo(9007199254740991L);
        }
        for(String literal:new String[]{"\"1\"","1.5","0","-1","9007199254740992","1e309","null","NaN"}) {
            assertThatThrownBy(()->{
                var parsed=input.body(request(("{\"revision\":"+literal+"}").getBytes(StandardCharsets.UTF_8)),"revision");
                DeviceInput.revision(parsed,"revision");
            }).isInstanceOf(DeviceFailure.class);
        }
    }

}
