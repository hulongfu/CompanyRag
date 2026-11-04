package com.company.rag.common.aspect;

import com.company.rag.common.annotation.AuditLog;
import com.company.rag.common.model.AuditLogContext;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.common.service.AuditLogService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import jakarta.servlet.http.HttpServletRequest;

@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
public class AuditLogAspect {

    private final AuditLogService auditLogService;
    private final ExpressionParser parser = new SpelExpressionParser();

    @Around("@annotation(auditLog)")
    public Object around(ProceedingJoinPoint point, AuditLog auditLog) throws Throwable {
        Object result = point.proceed();

        try {
            // 获取当前用户
            SecurityUser user = getCurrentUser();
            if (user == null) {
                return result;
            }

            // 解析 SpEL 表达式
            String targetId = parseSpel(auditLog.targetId(), point);
            String detail = parseSpel(auditLog.detail(), point);

            // 归属采集（ip 在调用侧解析，异步线程取不到 RequestContextHolder）
            AuditLogContext ctx = AuditLogContext.builder()
                    .actionType(auditLog.actionType())
                    .targetType(auditLog.targetType())
                    .targetId(targetId)
                    .detail(detail)
                    .userId(user.getUserId())
                    .tenantId(user.getTenantId() != null ? String.valueOf(user.getTenantId()) : null)
                    .ipAddress(resolveIp())
                    .build();

            // 按 async 分发：数据类异步批量、管理类同步直写
            if (auditLog.async()) {
                auditLogService.recordAsync(ctx);
            } else {
                auditLogService.record(ctx);
            }
        } catch (Exception e) {
            log.warn("审计日志记录失败：{}", e.getMessage());
        }

        return result;
    }

    /**
     * 从请求头解析真实客户端 IP：X-Forwarded-For（取首个）→ X-Real-IP → remoteAddr；无请求返回 null。
     */
    private String resolveIp() {
        ServletRequestAttributes attrs =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attrs == null) {
            return null;
        }
        HttpServletRequest request = attrs.getRequest();
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return request.getRemoteAddr();
    }

    private SecurityUser getCurrentUser() {
        // 无认证上下文（未登录/系统调用）时 getAuthentication() 可能为 null，需先判空
        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            return null;
        }
        Object principal = SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        if (principal instanceof SecurityUser) {
            return (SecurityUser) principal;
        }
        return null;
    }

    private String parseSpel(String expression, ProceedingJoinPoint point) {
        if (expression == null || expression.isEmpty()) {
            return "";
        }

        // 只读数据绑定沙箱：审计表达式只允许「变量 + 属性 getter + 字符串拼接」。
        // 禁用 StandardEvaluationContext 的类型引用/构造器/任意方法调用（如 getClass() 反射链），
        // 防止注解表达式未来接入外部输入时形成 SpEL 注入面
        SimpleEvaluationContext context = SimpleEvaluationContext.forReadOnlyDataBinding().build();
        // 用 MethodSignature 获取真实参数名（项目开启 -parameters 编译以保留之）
        String[] paramNames = null;
        if (point.getSignature() instanceof MethodSignature signature) {
            paramNames = signature.getParameterNames();
        }
        Object[] args = point.getArgs();

        for (int i = 0; i < args.length; i++) {
            // 始终绑定 arg{i}（位置参数），如 #arg0
            context.setVariable("arg" + i, args[i]);
            // 存在真实参数名时绑定命名参数，如 #request、#id
            if (paramNames != null && i < paramNames.length && paramNames[i] != null) {
                context.setVariable(paramNames[i], args[i]);
            }
        }

        try {
            Expression exp = parser.parseExpression(expression);
            Object value = exp.getValue(context);
            return value != null ? value.toString() : "";
        } catch (Exception e) {
            log.warn("SpEL 解析失败：{}", expression);
            return expression;
        }
    }
}
