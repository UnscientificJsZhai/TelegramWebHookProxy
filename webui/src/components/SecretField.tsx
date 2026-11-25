import {type ChangeEvent, useState} from 'react';
import {Button, IconButton, InputAdornment, TextField, type TextFieldProps} from '@mui/material';
import VisibilityOutlined from '@mui/icons-material/VisibilityOutlined';
import VisibilityOffOutlined from '@mui/icons-material/VisibilityOffOutlined';
import {isRedactedSecret} from '../settings';

const REDACTED_PLACEHOLDER = '已保存密钥（不回显；直接输入新值可替换）';

export default function SecretField(props: TextFieldProps) {
    const [visible, setVisible] = useState(false);
    const redacted = typeof props.value === 'string' && isRedactedSecret(props.value);
    const labelText = typeof props.label === 'string' ? props.label : '密钥';

    if (redacted) {
        return <TextField
            {...props}
            value=""
            type="password"
            placeholder={props.placeholder ?? REDACTED_PLACEHOLDER}
            autoComplete="off"
            slotProps={{
                ...props.slotProps,
                inputLabel: {
                    shrink: true,
                    ...(typeof props.slotProps?.inputLabel === 'object' ? props.slotProps.inputLabel : {}),
                },
                input: {
                    ...(typeof props.slotProps?.input === 'object' ? props.slotProps.input : {}),
                    endAdornment: <InputAdornment position="end">
                        <Button
                            size="small"
                            color="secondary"
                            disabled={props.disabled}
                            aria-label={`清空${labelText}`}
                            onClick={() => props.onChange?.({target: {value: ''}} as ChangeEvent<HTMLInputElement>)}
                            sx={{minWidth: 'auto', px: 1}}
                        >
                            清空
                        </Button>
                    </InputAdornment>,
                },
            }}
        />;
    }

    return <TextField {...props} type={visible ? 'text' : 'password'} autoComplete="off" slotProps={{
        ...props.slotProps,
        input: {
            ...(typeof props.slotProps?.input === 'object' ? props.slotProps.input : {}),
            endAdornment: <InputAdornment position="end"><IconButton size="small"
                                                                     aria-label={`${visible ? '隐藏' : '显示'}${labelText}`}
                                                                     onClick={() => setVisible(!visible)}
                                                                     edge="end">{visible ?
                <VisibilityOffOutlined fontSize="small"/> :
                <VisibilityOutlined fontSize="small"/>}</IconButton></InputAdornment>
        },
    }}/>;
}
