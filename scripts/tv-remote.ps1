Add-Type -AssemblyName PresentationFramework
Add-Type -AssemblyName PresentationCore
Add-Type -AssemblyName WindowsBase

$adbPath = "E:\AndroidDev\sdk\platform-tools\adb.exe"
if (-not (Test-Path $adbPath)) {
    $adbPath = "adb"
}

function Send-TvKey {
    param([string]$KeyCode)
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $adbPath
    $psi.Arguments = "shell input keyevent $KeyCode"
    $psi.CreateNoWindow = $true
    $psi.UseShellExecute = $false
    [System.Diagnostics.Process]::Start($psi) | Out-Null
}

function Launch-PrismCine {
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $adbPath
    $psi.Arguments = "shell am start -n com.prismcine.app/com.cinedeck.app.MainActivity"
    $psi.CreateNoWindow = $true
    $psi.UseShellExecute = $false
    [System.Diagnostics.Process]::Start($psi) | Out-Null
}

[xml]$xaml = @"
<Window xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
        xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
        Title="PrismCine 遥控器"
        Width="248" Height="500"
        WindowStyle="None"
        AllowsTransparency="True"
        Background="Transparent"
        Topmost="True"
        ResizeMode="NoResize"
        WindowStartupLocation="CenterScreen">
    <Window.Resources>
        <Style x:Key="PillBtn" TargetType="Button">
            <Setter Property="Foreground" Value="#F5F7FA"/>
            <Setter Property="Background" Value="#FF1D2434"/>
            <Setter Property="BorderBrush" Value="#38FFFFFF"/>
            <Setter Property="BorderThickness" Value="1"/>
            <Setter Property="FontSize" Value="13"/>
            <Setter Property="FontFamily" Value="Microsoft YaHei UI"/>
            <Setter Property="Cursor" Value="Hand"/>
            <Setter Property="Template">
                <Setter.Value>
                    <ControlTemplate TargetType="Button">
                        <Border x:Name="bd"
                                Background="{TemplateBinding Background}"
                                BorderBrush="{TemplateBinding BorderBrush}"
                                BorderThickness="{TemplateBinding BorderThickness}"
                                CornerRadius="16">
                            <ContentPresenter HorizontalAlignment="Center" VerticalAlignment="Center"/>
                        </Border>
                        <ControlTemplate.Triggers>
                            <Trigger Property="IsMouseOver" Value="True">
                                <Setter TargetName="bd" Property="Background" Value="#FF28334A"/>
                                <Setter TargetName="bd" Property="BorderBrush" Value="#FF7DD3FC"/>
                            </Trigger>
                            <Trigger Property="IsPressed" Value="True">
                                <Setter TargetName="bd" Property="Background" Value="#FF38BDF8"/>
                                <Setter Property="Foreground" Value="#FF0C0E14"/>
                            </Trigger>
                        </ControlTemplate.Triggers>
                    </ControlTemplate>
                </Setter.Value>
            </Setter>
        </Style>

        <Style x:Key="DpadBtn" TargetType="Button" BasedOn="{StaticResource PillBtn}">
            <Setter Property="FontSize" Value="16"/>
            <Setter Property="FontWeight" Value="Bold"/>
            <Setter Property="Template">
                <Setter.Value>
                    <ControlTemplate TargetType="Button">
                        <Border x:Name="bd"
                                Background="{TemplateBinding Background}"
                                BorderBrush="{TemplateBinding BorderBrush}"
                                BorderThickness="{TemplateBinding BorderThickness}"
                                CornerRadius="24">
                            <ContentPresenter HorizontalAlignment="Center" VerticalAlignment="Center"/>
                        </Border>
                        <ControlTemplate.Triggers>
                            <Trigger Property="IsMouseOver" Value="True">
                                <Setter TargetName="bd" Property="Background" Value="#FF2B3852"/>
                                <Setter TargetName="bd" Property="BorderBrush" Value="#FF7DD3FC"/>
                            </Trigger>
                            <Trigger Property="IsPressed" Value="True">
                                <Setter TargetName="bd" Property="Background" Value="#FF38BDF8"/>
                                <Setter Property="Foreground" Value="#FF0C0E14"/>
                            </Trigger>
                        </ControlTemplate.Triggers>
                    </ControlTemplate>
                </Setter.Value>
            </Setter>
        </Style>

        <Style x:Key="OkBtn" TargetType="Button">
            <Setter Property="Foreground" Value="#FF0B1120"/>
            <Setter Property="FontSize" Value="15"/>
            <Setter Property="FontWeight" Value="Bold"/>
            <Setter Property="FontFamily" Value="Microsoft YaHei UI"/>
            <Setter Property="Cursor" Value="Hand"/>
            <Setter Property="Template">
                <Setter.Value>
                    <ControlTemplate TargetType="Button">
                        <Border x:Name="bd" CornerRadius="32" BorderBrush="#CCFFFFFF" BorderThickness="1.5">
                            <Border.Background>
                                <LinearGradientBrush StartPoint="0,0" EndPoint="1,1">
                                    <GradientStop Color="#FF7DD3FC" Offset="0"/>
                                    <GradientStop Color="#FF38BDF8" Offset="1"/>
                                </LinearGradientBrush>
                            </Border.Background>
                            <ContentPresenter HorizontalAlignment="Center" VerticalAlignment="Center"/>
                        </Border>
                        <ControlTemplate.Triggers>
                            <Trigger Property="IsMouseOver" Value="True">
                                <Setter TargetName="bd" Property="Opacity" Value="0.92"/>
                            </Trigger>
                            <Trigger Property="IsPressed" Value="True">
                                <Setter TargetName="bd" Property="Opacity" Value="0.72"/>
                            </Trigger>
                        </ControlTemplate.Triggers>
                    </ControlTemplate>
                </Setter.Value>
            </Setter>
        </Style>
    </Window.Resources>

    <Border CornerRadius="28" Background="#F20F1420" BorderBrush="#487DD3FC" BorderThickness="1.5" Margin="8">
        <Border.Effect>
            <DropShadowEffect BlurRadius="18" ShadowDepth="4" Opacity="0.55" Color="#000000"/>
        </Border.Effect>

        <StackPanel Margin="16,14,16,16">
            <!-- 顶部可拖拽标题栏 -->
            <Grid x:Name="TitleBar" Background="Transparent" Margin="0,0,0,12">
                <StackPanel Orientation="Horizontal" VerticalAlignment="Center">
                    <Ellipse Width="8" Height="8" Fill="#FF34D399" Margin="0,0,7,0"/>
                    <TextBlock Text="PrismCine 遥控器" Foreground="#F5F7FA" FontSize="13" FontWeight="SemiBold" FontFamily="Microsoft YaHei UI"/>
                </StackPanel>
                <Button x:Name="BtnClose" Content="✕" Width="26" Height="26" HorizontalAlignment="Right"
                        Style="{StaticResource PillBtn}" FontSize="11"/>
            </Grid>

            <!-- 圆形方向盘 -->
            <Border CornerRadius="92" Background="#FF151B28" BorderBrush="#28FFFFFF" BorderThickness="1"
                    Width="184" Height="184" HorizontalAlignment="Center" Margin="0,4,0,16">
                <Grid>
                    <Button x:Name="BtnUp" Content="▲" Width="54" Height="46" VerticalAlignment="Top" Margin="0,8,0,0" Style="{StaticResource DpadBtn}"/>
                    <Button x:Name="BtnDown" Content="▼" Width="54" Height="46" VerticalAlignment="Bottom" Margin="0,0,0,8" Style="{StaticResource DpadBtn}"/>
                    <Button x:Name="BtnLeft" Content="◀" Width="46" Height="54" HorizontalAlignment="Left" Margin="8,0,0,0" Style="{StaticResource DpadBtn}"/>
                    <Button x:Name="BtnRight" Content="▶" Width="46" Height="54" HorizontalAlignment="Right" Margin="0,0,8,0" Style="{StaticResource DpadBtn}"/>
                    <Button x:Name="BtnOk" Content="OK" Width="64" Height="64" Style="{StaticResource OkBtn}"/>
                </Grid>
            </Border>

            <!-- 返回 / 主页 / 菜单 -->
            <UniformGrid Columns="3" Margin="0,0,0,12">
                <Button x:Name="BtnBack" Content="↩ 返回" Height="38" Margin="0,0,5,0" Style="{StaticResource PillBtn}"/>
                <Button x:Name="BtnHome" Content="⌂ 主页" Height="38" Margin="3,0,3,0" Style="{StaticResource PillBtn}"/>
                <Button x:Name="BtnMenu" Content="☰ 菜单" Height="38" Margin="5,0,0,0" Style="{StaticResource PillBtn}"/>
            </UniformGrid>

            <!-- 播放控制 -->
            <UniformGrid Columns="3" Margin="0,0,0,12">
                <Button x:Name="BtnRew" Content="⏪" Height="36" Margin="0,0,5,0" Style="{StaticResource PillBtn}"/>
                <Button x:Name="BtnPlayPause" Content="⏯" Height="36" Margin="3,0,3,0" Style="{StaticResource PillBtn}"/>
                <Button x:Name="BtnFwd" Content="⏩" Height="36" Margin="5,0,0,0" Style="{StaticResource PillBtn}"/>
            </UniformGrid>

            <!-- 音量控制 -->
            <UniformGrid Columns="3" Margin="0,0,0,12">
                <Button x:Name="BtnVolDown" Content="🔉 -" Height="34" Margin="0,0,5,0" Style="{StaticResource PillBtn}"/>
                <Button x:Name="BtnMute" Content="🔇" Height="34" Margin="3,0,3,0" Style="{StaticResource PillBtn}"/>
                <Button x:Name="BtnVolUp" Content="🔊 +" Height="34" Margin="5,0,0,0" Style="{StaticResource PillBtn}"/>
            </UniformGrid>

            <!-- 一键打开 App -->
            <Button x:Name="BtnLaunch" Content="▶ 打开 PrismCine" Height="36" Style="{StaticResource PillBtn}" Margin="0,0,0,10"/>

            <TextBlock x:Name="StatusText" Text="键盘也可用：方向键 / 回车 / Esc"
                       Foreground="#828B99" FontSize="11" HorizontalAlignment="Center"
                       FontFamily="Microsoft YaHei UI"/>
        </StackPanel>
    </Border>
</Window>
"@

$reader = New-Object System.Xml.XmlNodeReader $xaml
$window = [Windows.Markup.XamlReader]::Load($reader)

$statusText = $window.FindName("StatusText")
function Trigger-Key {
    param([string]$KeyCode, [string]$Label)
    Send-TvKey $KeyCode
    $statusText.Text = "已发送：$Label"
}

$window.FindName("TitleBar").Add_MouseLeftButtonDown({ $window.DragMove() })
$window.FindName("BtnClose").Add_Click({ $window.Close() })

$window.FindName("BtnUp").Add_Click({ Trigger-Key "KEYCODE_DPAD_UP" "上 ▲" })
$window.FindName("BtnDown").Add_Click({ Trigger-Key "KEYCODE_DPAD_DOWN" "下 ▼" })
$window.FindName("BtnLeft").Add_Click({ Trigger-Key "KEYCODE_DPAD_LEFT" "左 ◀" })
$window.FindName("BtnRight").Add_Click({ Trigger-Key "KEYCODE_DPAD_RIGHT" "右 ▶" })
$window.FindName("BtnOk").Add_Click({ Trigger-Key "KEYCODE_DPAD_CENTER" "确认 OK" })

$window.FindName("BtnBack").Add_Click({ Trigger-Key "KEYCODE_BACK" "返回 ↩" })
$window.FindName("BtnHome").Add_Click({ Trigger-Key "KEYCODE_HOME" "主页 ⌂" })
$window.FindName("BtnMenu").Add_Click({ Trigger-Key "KEYCODE_MENU" "菜单 ☰" })

$window.FindName("BtnRew").Add_Click({ Trigger-Key "KEYCODE_MEDIA_REWIND" "快退 ⏪" })
$window.FindName("BtnPlayPause").Add_Click({ Trigger-Key "KEYCODE_MEDIA_PLAY_PAUSE" "播放/暂停 ⏯" })
$window.FindName("BtnFwd").Add_Click({ Trigger-Key "KEYCODE_MEDIA_FAST_FORWARD" "快进 ⏩" })

$window.FindName("BtnVolDown").Add_Click({ Trigger-Key "KEYCODE_VOLUME_DOWN" "音量 -" })
$window.FindName("BtnMute").Add_Click({ Trigger-Key "KEYCODE_VOLUME_MUTE" "静音" })
$window.FindName("BtnVolUp").Add_Click({ Trigger-Key "KEYCODE_VOLUME_UP" "音量 +" })

$window.FindName("BtnLaunch").Add_Click({
    Launch-PrismCine
    $statusText.Text = "已唤起 PrismCine"
})

# 支持电脑键盘直接当遥控器
$window.Add_KeyDown({
    param($sender, $e)
    switch ($e.Key) {
        "Up"     { Trigger-Key "KEYCODE_DPAD_UP" "上 ▲"; $e.Handled = $true }
        "Down"   { Trigger-Key "KEYCODE_DPAD_DOWN" "下 ▼"; $e.Handled = $true }
        "Left"   { Trigger-Key "KEYCODE_DPAD_LEFT" "左 ◀"; $e.Handled = $true }
        "Right"  { Trigger-Key "KEYCODE_DPAD_RIGHT" "右 ▶"; $e.Handled = $true }
        "Return" { Trigger-Key "KEYCODE_DPAD_CENTER" "确认 OK"; $e.Handled = $true }
        "Space"  { Trigger-Key "KEYCODE_DPAD_CENTER" "确认 OK"; $e.Handled = $true }
        "Escape" { Trigger-Key "KEYCODE_BACK" "返回 ↩"; $e.Handled = $true }
        "Back"   { Trigger-Key "KEYCODE_BACK" "返回 ↩"; $e.Handled = $true }
        "H"      { Trigger-Key "KEYCODE_HOME" "主页 ⌂"; $e.Handled = $true }
    }
})

$window.Add_Loaded({
    $window.Topmost = $true
    $window.Activate() | Out-Null
})

$window.ShowDialog() | Out-Null
